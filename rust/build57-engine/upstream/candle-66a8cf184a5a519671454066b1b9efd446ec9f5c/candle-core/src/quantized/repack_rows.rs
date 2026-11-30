// Slice planning only: no allocation, quantization, unsafe code or CPU dispatch.
// A one-row request keeps its existing GEMV; 2/3 rows still use generic matmul.
pub(super) fn packed_prefix_rows(m: usize) -> usize {
    if m == 1 { 1 } else { m / 4 * 4 }
}

pub(super) struct RowSlices<'a> {
    pub(super) tail_m: usize,
    pub(super) lhs_prefix: &'a [f32],
    pub(super) lhs_tail: &'a [f32],
    pub(super) dst_prefix: &'a mut [f32],
    pub(super) dst_tail: &'a mut [f32],
}

pub(super) fn split_rows<'a>(
    (m, k, n): (usize, usize, usize),
    lhs: &'a [f32],
    dst: &'a mut [f32],
) -> Option<RowSlices<'a>> {
    if m == 0 || k == 0 || n == 0 {
        return None;
    }
    if lhs.len() != m.checked_mul(k)? || dst.len() != m.checked_mul(n)? {
        return None;
    }
    let prefix_m = packed_prefix_rows(m);
    let (lhs_prefix, lhs_tail) = lhs.split_at(prefix_m.checked_mul(k)?);
    let (dst_prefix, dst_tail) = dst.split_at_mut(prefix_m.checked_mul(n)?);
    Some(RowSlices { tail_m: m - prefix_m, lhs_prefix, lhs_tail, dst_prefix, dst_tail })
}

#[cfg(test)]
mod tests {
    use super::*;

    const ROWS: &[usize] = &[1, 2, 3, 4, 5, 6, 7, 8, 9, 15, 16, 17, 31, 32, 33];

    #[test]
    fn complete_prefix_without_padding_preserves_decode_and_short_fallback() {
        let expected = [1, 0, 0, 4, 4, 4, 4, 8, 8, 12, 16, 16, 28, 32, 32];
        for (&m, &prefix) in ROWS.iter().zip(expected.iter()) {
            assert_eq!(packed_prefix_rows(m), prefix, "m={m}");
            assert_eq!(prefix + (m - prefix), m);
            assert!(m == 1 || prefix % 4 == 0);
            assert!(m - prefix <= 3);
        }
        assert_eq!(packed_prefix_rows(0), 0);
        assert_eq!(packed_prefix_rows(usize::MAX), usize::MAX - 3);
    }

    #[test]
    fn slices_keep_exact_row_offsets_and_disjoint_output_ownership() {
        for &m in ROWS {
            let (k, n) = (7, 5);
            let lhs: Vec<f32> = (0..m * k).map(|i| i as f32).collect();
            let mut dst = vec![f32::NAN; m * n];
            let prefix = packed_prefix_rows(m);
            {
                let rows = split_rows((m, k, n), &lhs, &mut dst).unwrap();
                assert_eq!(rows.lhs_prefix, &lhs[..prefix * k]);
                assert_eq!(rows.lhs_tail, &lhs[prefix * k..]);
                assert_eq!(rows.tail_m, m - prefix);
                assert_eq!(rows.dst_prefix.len(), prefix * n);
                assert_eq!(rows.dst_tail.len(), (m - prefix) * n);
                rows.dst_prefix.fill(11.0);
                rows.dst_tail.fill(-7.0);
            }
            assert!(dst[..prefix * n].iter().all(|&v| v == 11.0));
            assert!(dst[prefix * n..].iter().all(|&v| v == -7.0));
        }
    }

    fn matmul(lhs: &[f32], weights: &[f32], k: usize, n: usize, dst: &mut [f32]) {
        for (row, out) in lhs.chunks_exact(k).zip(dst.chunks_exact_mut(n)) {
            for (col, value) in out.iter_mut().enumerate() {
                *value = row.iter().zip(&weights[col * k..(col + 1) * k])
                    .map(|(&a, &b)| f64::from(a) * f64::from(b)).sum::<f64>() as f32;
            }
        }
    }

    #[test]
    fn split_dense_numeric_oracle_covers_every_tail_and_output_stride() {
        for &m in ROWS {
            for k in [1, 7, 32, 256, 512, 1024] {
                for n in [1, 5, 8, 16] {
                    let lhs: Vec<f32> = (0..m * k).map(|i| ((i * 13 % 127) as f32 - 63.0) / 64.0).collect();
                    let weights: Vec<f32> = (0..n * k).map(|i| ((i * 7 % 67) as f32 - 33.0) / 32.0).collect();
                    let mut expected = vec![f32::NAN; m * n];
                    matmul(&lhs, &weights, k, n, &mut expected);
                    let mut actual = vec![f32::NAN; m * n];
                    let rows = split_rows((m, k, n), &lhs, &mut actual).unwrap();
                    matmul(rows.lhs_prefix, &weights, k, n, rows.dst_prefix);
                    matmul(rows.lhs_tail, &weights, k, n, rows.dst_tail);
                    assert!(actual.iter().zip(expected.iter()).all(|(a, b)| a.to_bits() == b.to_bits()), "m={m},k={k},n={n}");
                }
            }
        }
    }

    #[test]
    fn lengths_and_overflows_are_refused_without_writing_output() {
        for shape in [(0, 8, 4), (4, 0, 4), (4, 8, 0), (usize::MAX, 2, 4), (usize::MAX, 1, 2)] {
            let mut dst = [31.0; 8];
            assert!(split_rows(shape, &[0.0; 8], &mut dst).is_none());
            assert_eq!(dst, [31.0; 8]);
        }
        for lhs_len in [27, 28, 29] {
            for dst_len in [19, 20, 21] {
                let lhs = vec![0.0; lhs_len];
                let mut dst = vec![31.0; dst_len];
                assert_eq!(split_rows((4, 7, 5), &lhs, &mut dst).is_some(), lhs_len == 28 && dst_len == 20);
                assert!(dst.iter().all(|&v| v == 31.0));
            }
        }
    }
}
