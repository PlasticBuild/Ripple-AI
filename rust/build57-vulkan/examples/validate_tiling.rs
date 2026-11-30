//! Separate numerical fixture for 601 independent activation rows: 256/256/89.
//! This validates tiled GPU products and concatenation, not the provider wrapper itself.

#[cfg(feature = "vulkan")]
fn main() -> Result<(), Box<dyn std::error::Error>> {
    use ripple_vulkan::{Cancellation, Q4KMatrix, Q8Block, Q8Matrix, VulkanDevice, VulkanMatrix};
    use std::time::{Duration, Instant};

    fn check_tiles(gpu: &VulkanDevice, weights: &VulkanMatrix, input: &[f32], expected: &[f32],
                   rows: usize, cols: usize, format: &str) -> Result<f32, Box<dyn std::error::Error>> {
        let cancellation = Cancellation::default();
        let deadline = Instant::now() + Duration::from_secs(10);
        let resident_bytes = weights.resident_bytes();
        let mut actual = Vec::with_capacity(expected.len());
        let mut batches = Vec::new();
        for tile in input.chunks(256 * cols) {
            let batch = tile.len() / cols;
            let output = gpu.mul(weights, tile, &cancellation, deadline)?;
            assert_eq!(output.len(), batch * rows);
            actual.extend(output);
            batches.push(batch);
            assert_eq!(gpu.resident_bytes(), resident_bytes);
        }
        assert_eq!(batches, vec![256, 256, 89]);
        assert_eq!(actual.len(), 601 * rows);
        assert_eq!(actual.len(), expected.len());
        let mut worst = 0.0f32;
        for (index, (&value, &reference)) in actual.iter().zip(expected).enumerate() {
            let error = (value - reference).abs();
            worst = worst.max(error);
            if error > 3e-4 + 2e-5 * reference.abs() {
                return Err(format!("{format} tiled order/value mismatch batch={} row={}: {value} vs {reference}",
                                   index / rows, index % rows).into());
            }
        }
        assert!(!gpu.is_retired());
        println!("PASS format={format} batches={batches:?} rows={rows} cols={cols} worstAbsoluteError={worst}");
        Ok(worst)
    }

    let allow_software = std::env::args().any(|value| value == "--allow-software-test");
    let gpu = VulkanDevice::open(64 * 1024 * 1024, allow_software)?;
    println!("backend=Vulkan info={:?}", gpu.info());
    let rows = 5;
    let cols = 512;
    // Distinct activation rows make loss, duplication and reordering at both tile boundaries visible.
    let input: Vec<f32> = (0..601).flat_map(|batch| (0..cols).map(move |column| {
        ((batch % 31) as f32 - 15.) / 16. + ((column * 17 + batch * 13) % 97) as f32 / 128. - 0.375
    })).collect();
    let mut seed = 570601u32;
    let mut random = || { seed = seed.wrapping_mul(1664525).wrapping_add(1013904223); seed };
    let mut blocks = Vec::new();
    for index in 0..rows * (cols / 32) {
        let mut values = [0i8; 32];
        for value in &mut values { *value = (random() >> 24) as i8; }
        blocks.push(Q8Block { scale: (index % 7 + 1) as f32 / 1024., values });
    }
    let q8 = Q8Matrix::new(rows, cols, blocks)?;
    let expected = q8.mul_reference(&input, &Cancellation::default())?;
    let resident = gpu.upload(&q8, &Cancellation::default())?;
    let q8_worst = check_tiles(&gpu, &resident, &input, &expected, rows, cols, "Q8_0")?;
    drop(resident);
    assert_eq!(gpu.resident_bytes(), 0);

    let mut raw = Vec::new();
    for index in 0..rows * (cols / 256) {
        let half = [0x1c00u16, 0x1800, 0x9c00, 0x1400][index % 4];
        raw.extend_from_slice(&half.to_le_bytes());
        raw.extend_from_slice(&0x1400u16.to_le_bytes());
        for _ in 0..140 { raw.push((random() >> 24) as u8); }
    }
    let q4k = Q4KMatrix::new(rows, cols, raw)?;
    let expected = q4k.mul_reference(&input, &Cancellation::default())?;
    let resident = gpu.upload_q4k(&q4k, &Cancellation::default())?;
    let q4k_worst = check_tiles(&gpu, &resident, &input, &expected, rows, cols, "Q4_K")?;
    drop(resident);
    assert_eq!(gpu.resident_bytes(), 0);
    println!("PASS tiledCases=2 GPUProducts=6 batchOrder=256/256/89 worstAbsoluteError={} residentBytes=0",
             q8_worst.max(q4k_worst));
    Ok(())
}

#[cfg(not(feature = "vulkan"))]
fn main() { panic!("validation requires --features vulkan"); }
