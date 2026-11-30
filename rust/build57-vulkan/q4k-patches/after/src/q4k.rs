use crate::{validate_input, Cancellation, ComputeError};

const BLOCK_VALUES: usize = 256;
const BLOCK_BYTES: usize = 144;

/// Unmodified GGUF Q4_K blocks: two fp16 values, 12 scale bytes and 128 packed nibbles.
#[derive(Clone, Debug)]
pub struct Q4KMatrix {
    rows: usize,
    cols: usize,
    raw_blocks: Vec<u8>,
}

impl Q4KMatrix {
    pub fn new(rows: usize, cols: usize, raw_blocks: Vec<u8>) -> Result<Self, ComputeError> {
        if rows == 0 || cols == 0 || cols % BLOCK_VALUES != 0
            || rows.checked_mul(cols / BLOCK_VALUES)
                .and_then(|blocks| blocks.checked_mul(BLOCK_BYTES)) != Some(raw_blocks.len())
        {
            return Err(ComputeError::Shape);
        }
        for block in raw_blocks.chunks_exact(BLOCK_BYTES) {
            for half in block[..4].chunks_exact(2) {
                let bits = u16::from_le_bytes([half[0], half[1]]);
                if bits & 0x7c00 == 0x7c00 { return Err(ComputeError::NonFinite); }
            }
        }
        Ok(Self { rows, cols, raw_blocks })
    }

    pub fn rows(&self) -> usize { self.rows }
    pub fn cols(&self) -> usize { self.cols }
    pub fn raw_bytes(&self) -> &[u8] { &self.raw_blocks }

    /// Independent scalar f64 decoding and accumulation; never expands a resident weight matrix.
    pub fn mul_reference(&self, input: &[f32], cancel: &Cancellation) -> Result<Vec<f32>, ComputeError> {
        cancel.check()?;
        let batches = validate_input(input, self.cols)?;
        let length = batches.checked_mul(self.rows).ok_or(ComputeError::Shape)?;
        let mut output = vec![0.; length];
        let blocks_per_row = self.cols / BLOCK_VALUES;
        for batch in 0..batches {
            for row in 0..self.rows {
                let mut sum = 0.0f64;
                for block_index in 0..blocks_per_row {
                    cancel.check()?;
                    let offset = (row * blocks_per_row + block_index) * BLOCK_BYTES;
                    let block = &self.raw_blocks[offset..offset + BLOCK_BYTES];
                    let d = half_to_f64(u16::from_le_bytes([block[0], block[1]]));
                    let dmin = half_to_f64(u16::from_le_bytes([block[2], block[3]]));
                    let scales = &block[4..16];
                    for group in 0..8 {
                        let (scale, minimum) = if group < 4 {
                            (scales[group] & 63, scales[group + 4] & 63)
                        } else {
                            ((scales[group + 4] & 15) | ((scales[group - 4] >> 6) << 4),
                             (scales[group + 4] >> 4) | ((scales[group] >> 6) << 4))
                        };
                        for column in 0..32 {
                            let packed = block[16 + (group / 2) * 32 + column];
                            let quant = if group % 2 == 0 { packed & 15 } else { packed >> 4 };
                            let weight = d * f64::from(scale) * f64::from(quant)
                                - dmin * f64::from(minimum);
                            let x = input[batch * self.cols + block_index * BLOCK_VALUES + group * 32 + column];
                            sum += weight * f64::from(x);
                        }
                    }
                }
                let value = sum as f32;
                if !value.is_finite() { return Err(ComputeError::NonFinite); }
                output[batch * self.rows + row] = value;
            }
        }
        cancel.check()?;
        Ok(output)
    }
}

fn half_to_f64(bits: u16) -> f64 {
    let sign = if bits & 0x8000 == 0 { 1.0 } else { -1.0 };
    let exponent = i32::from((bits >> 10) & 31);
    let mantissa = f64::from(bits & 1023);
    if exponent == 0 {
        sign * mantissa * 2.0f64.powi(-24)
    } else {
        sign * (1.0 + mantissa / 1024.0) * 2.0f64.powi(exponent - 15)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, atomic::{AtomicUsize, Ordering}};

    fn adversarial_block() -> (Vec<u8>, [u8; 8], [u8; 8]) {
        let scales = [0, 1, 31, 63, 16, 32, 47, 62];
        let minima = [63, 31, 1, 0, 62, 47, 32, 16];
        let mut block = vec![0; BLOCK_BYTES];
        block[..2].copy_from_slice(&0x3800u16.to_le_bytes());
        block[2..4].copy_from_slice(&0x3400u16.to_le_bytes());
        for index in 0..4 {
            block[4 + index] = scales[index] | ((scales[index + 4] >> 4) << 6);
            block[8 + index] = minima[index] | ((minima[index + 4] >> 4) << 6);
            block[12 + index] = (scales[index + 4] & 15) | ((minima[index + 4] & 15) << 4);
        }
        for group in 0..4 {
            for index in 0..32 {
                let low = ((group * 2 + index) % 16) as u8;
                let high = ((group * 2 + 1 + index) % 16) as u8;
                block[16 + group * 32 + index] = low | (high << 4);
            }
        }
        (block, scales, minima)
    }

    #[test]
    fn every_scale_high_bit_and_nibble_position_matches_known_values() {
        let (block, scales, minima) = adversarial_block();
        let matrix = Q4KMatrix::new(1, 256, block.clone()).unwrap();
        assert_eq!(matrix.raw_bytes(), block.as_slice());
        for column in 0..256 {
            let mut input = vec![0.; 256];
            input[column] = 1.;
            let group = column / 32;
            let quant = ((group + column % 32) % 16) as f64;
            let expected = (0.5 * f64::from(scales[group]) * quant
                - 0.25 * f64::from(minima[group])) as f32;
            assert_eq!(matrix.mul_reference(&input, &Cancellation::default()).unwrap(), vec![expected]);
        }
    }

    #[test]
    fn raw_q4k_shapes_halves_batches_and_row_boundaries_are_checked() {
        let (block, _, _) = adversarial_block();
        assert_eq!(Q4KMatrix::new(1, 255, block.clone()).unwrap_err(), ComputeError::Shape);
        assert_eq!(Q4KMatrix::new(1, 256, block[..143].to_vec()).unwrap_err(), ComputeError::Shape);
        assert_eq!(Q4KMatrix::new(usize::MAX, 512, vec![]).unwrap_err(), ComputeError::Shape);
        for offset in [0, 2] {
            for bits in [0x7c00u16, 0xfc00, 0x7e00] {
                let mut invalid = block.clone();
                invalid[offset..offset + 2].copy_from_slice(&bits.to_le_bytes());
                assert_eq!(Q4KMatrix::new(1, 256, invalid).unwrap_err(), ComputeError::NonFinite);
            }
        }
        let mut second = block.clone();
        second[..2].copy_from_slice(&0xb800u16.to_le_bytes());
        let matrix = Q4KMatrix::new(2, 512, [block.clone(), second.clone(), second, block].concat()).unwrap();
        let mut input = vec![0.; 1024];
        input[0] = 1.; input[1023] = 1.;
        let actual = matrix.mul_reference(&input, &Cancellation::default()).unwrap();
        assert_eq!(actual, vec![-15.75, -15.75, -190., 182.]);
        assert_eq!(matrix.mul_reference(&[f32::NAN; 512], &Cancellation::default()), Err(ComputeError::NonFinite));
        assert_eq!(half_to_f64(1), 2.0f64.powi(-24));
        assert_eq!(half_to_f64(0x8001), -2.0f64.powi(-24));
        assert_eq!(half_to_f64(0x7bff), 65504.0);
    }

    #[test]
    fn cancellation_is_checked_again_after_the_final_q4k_block() {
        let (block, _, _) = adversarial_block();
        let matrix = Q4KMatrix::new(1, 256, block).unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let counter = calls.clone();
        let cancellation = Cancellation::with_probe(Arc::new(move || counter.fetch_add(1, Ordering::AcqRel) >= 2));
        assert_eq!(matrix.mul_reference(&[1.; 256], &cancellation), Err(ComputeError::Cancelled));
        assert_eq!(calls.load(Ordering::Acquire), 3);
    }
}
