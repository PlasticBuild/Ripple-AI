// These tests execute real ARM kernels. Host slice tests do not qualify them.
use super::{try_matmul_f32, PackedCache, PackedKind};
use crate::quantized::k_quants::{BlockQ4K, BlockQ4_0, BlockQ5K, BlockQ6K, BlockQ8_0, GgmlType};
use crate::quantized::QuantizedType;
use crate::Result;

const ROWS: &[usize] = &[1, 2, 3, 4, 5, 6, 7, 8, 9, 15, 16, 17, 31, 32, 33];
// Same normalized per-element dot-product error bound as quantized_tests.rs.
// Exact prefix/tail checks below are stronger checks of the changed row split.
const NORMALIZED_DOT_ERROR: f32 = 0.02;

fn bits_equal(actual: &[f32], expected: &[f32], label: &str) {
    assert_eq!(actual.len(), expected.len());
    for (i, (&a, &b)) in actual.iter().zip(expected).enumerate() {
        assert_eq!(a.to_bits(), b.to_bits(), "{label}: index={i}, actual={a}, expected={b}");
    }
}

fn pattern(i: usize, kind: usize, salt: usize) -> f32 {
    match kind {
        0 => 0.0,
        1 => ((i * salt % 127) as f32 - 63.0) / 64.0,
        2 => if i % 2 == 0 { 0.75 } else { -0.75 },
        3 => ((i * salt % 127) as f32 - 63.0) * 16.0,
        _ => unreachable!(),
    }
}

fn exercise<T: GgmlType>(alignment: usize) -> Result<()> {
    let features = crate::cpu::features::get();
    assert!(features.dotprod || features.i8mm, "ARM kernel acceptance requires dotprod or i8mm; not a numeric pass on scalar-only hardware");
    for k in [256, 512, 1024] {
        for n in [alignment, alignment * 3] {
            for input_kind in 0..4 {
                let floats: Vec<f32> = (0..n * k).map(|i| pattern(i, input_kind, 7)).collect();
                let mut weights = vec![T::zeros(); n * k / T::BLCK_SIZE];
                T::from_float(&floats, &mut weights);
                let cache = PackedCache::new();
                for &m in ROWS {
                    let lhs: Vec<f32> = (0..m * k).map(|i| pattern(i, input_kind, 13)).collect();
                    let mut generic = vec![f32::NAN; m * n];
                    weights.matmul_t((m, k, n), &lhs, &mut generic)?;
                    let mut actual = vec![f32::NAN; m * n];
                    let accepted = try_matmul_f32(&weights, &cache, (m, k, n), &lhs, &mut actual)?;
                    let prefix_m = if m == 1 { 1 } else { m / 4 * 4 };
                    let kind = PackedKind::select(T::DTYPE, (prefix_m, k, n));
                    assert_eq!(accepted, kind.is_some(), "dtype={:?},m={m},k={k},n={n}", T::DTYPE);
                    let Some(kind) = kind else {
                        assert!(actual.iter().all(|v| v.is_nan()));
                        continue;
                    };
                    let old_aligned_cache = PackedCache::new();
                    let packed = old_aligned_cache.get_or_init(kind, || kind.pack(&weights, n));
                    let mut old_aligned = vec![f32::NAN; prefix_m * n];
                    kind.matmul((prefix_m, k, n), &lhs[..prefix_m * k], packed, &mut old_aligned)?;
                    bits_equal(&actual[..prefix_m * n], &old_aligned, "unchanged aligned packed prefix");
                    bits_equal(&actual[prefix_m * n..], &generic[prefix_m * n..], "unchanged generic tail");
                    let lhs_scale = lhs.iter().map(|v| v.abs()).fold(0.0_f32, f32::max);
                    let rhs_scale = floats.iter().map(|v| v.abs()).fold(0.0_f32, f32::max);
                    let scale = (lhs_scale * rhs_scale).max(1.0);
                    for (i, (&a, &b)) in actual.iter().zip(&generic).enumerate() {
                        let error = (a - b).abs() / k as f32 / scale;
                        assert!(a.is_finite() && b.is_finite() && error <= NORMALIZED_DOT_ERROR,
                            "dtype={:?},m={m},k={k},n={n},kind={input_kind},index={i},error={error},actual={a},generic={b}", T::DTYPE);
                    }
                    let mut fresh = vec![f32::NAN; m * n];
                    assert!(try_matmul_f32(&weights, &PackedCache::new(), (m, k, n), &lhs, &mut fresh)?);
                    bits_equal(&actual, &fresh, "cache reuse versus fresh pack");
                }
            }
        }
    }
    // Aligned and unaligned row counts must both refuse unsupported widths.
    let (k, n) = (256, alignment + 1);
    let mut weights = vec![T::zeros(); n * k / T::BLCK_SIZE];
    T::from_float(&vec![0.25; n * k], &mut weights);
    for m in [1, 4, 5, 7, 8, 9] {
        let mut output = vec![17.0; m * n];
        assert!(!try_matmul_f32(&weights, &PackedCache::new(), (m, k, n), &vec![0.5; m * k], &mut output)?);
        assert!(output.iter().all(|&value| value == 17.0));
    }
    Ok(())
}

#[test]
fn q4_0_prefix_and_tail() -> Result<()> { exercise::<BlockQ4_0>(4) }
#[test]
fn q4k_prefix_and_tail() -> Result<()> { exercise::<BlockQ4K>(8) }
#[test]
fn q5k_prefix_and_tail() -> Result<()> { exercise::<BlockQ5K>(8) }
#[test]
fn q6k_prefix_and_tail() -> Result<()> { exercise::<BlockQ6K>(8) }
#[test]
fn q8_0_prefix_and_tail() -> Result<()> { exercise::<BlockQ8_0>(4) }

#[test]
fn malformed_admitted_shape_fails_before_output_or_cache_write() {
    let features = crate::cpu::features::get();
    assert!(features.dotprod || features.i8mm);
    let weights = vec![BlockQ8_0::zeros(); 8 * 256 / 32];
    let cache = PackedCache::new();
    let mut output = vec![17.0; 5 * 8];
    assert!(try_matmul_f32(&weights, &cache, (5, 256, 8), &vec![0.0; 5 * 256 - 1], &mut output).is_err());
    assert!(output.iter().all(|&value| value == 17.0));
    assert!(cache.q8_0x4.get().is_none());
}
