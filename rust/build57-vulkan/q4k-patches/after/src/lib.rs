//! Owned Rust compute primitives for Ripple's inference engine.
//! The Vulkan feature uses wgpu's Vulkan backend exclusively. No llama.cpp calls.

use std::fmt;
use std::sync::{Arc, atomic::{AtomicBool, Ordering}};

mod q4k;
pub use q4k::Q4KMatrix;

#[cfg(feature = "vulkan")]
mod gpu;
#[cfg(feature = "vulkan")]
pub use gpu::{VulkanDevice, VulkanMatrix, VulkanInfo};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ComputeError {
    Shape, NonFinite, Cancelled, Deadline, Unavailable(String),
    Budget, Device(String), Retired,
}
impl fmt::Display for ComputeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { write!(f, "{self:?}") }
}
impl std::error::Error for ComputeError {}

#[derive(Clone, Default)]
pub struct Cancellation {
    flag: Arc<AtomicBool>,
    probe: Option<Arc<dyn Fn() -> bool + Send + Sync>>,
}
impl Cancellation {
    /// Shares the caller's request cancellation without polling a copied flag.
    pub fn with_probe(probe: Arc<dyn Fn() -> bool + Send + Sync>) -> Self {
        Self { flag: Arc::new(AtomicBool::new(false)), probe: Some(probe) }
    }
    pub fn cancel(&self) { self.flag.store(true, Ordering::Release); }
    pub fn check(&self) -> Result<(), ComputeError> {
        if self.flag.load(Ordering::Acquire) || self.probe.as_ref().is_some_and(|p| p()) {
            Err(ComputeError::Cancelled)
        } else { Ok(()) }
    }
}

/// A GGUF Q8_0 block: one f32 scale and 32 signed quantized values.
/// Input GGUF fp16 scales must be converted exactly by its loader.
#[derive(Clone, Debug)]
pub struct Q8Block { pub scale: f32, pub values: [i8; 32] }

#[derive(Clone, Debug)]
pub struct Q8Matrix { rows: usize, cols: usize, blocks: Vec<Q8Block> }
impl Q8Matrix {
    pub fn new(rows: usize, cols: usize, blocks: Vec<Q8Block>) -> Result<Self, ComputeError> {
        if rows == 0 || cols == 0 || cols % 32 != 0 ||
            rows.checked_mul(cols / 32) != Some(blocks.len()) {
            return Err(ComputeError::Shape);
        }
        if blocks.iter().any(|b| !b.scale.is_finite()) { return Err(ComputeError::NonFinite); }
        Ok(Self { rows, cols, blocks })
    }
    pub fn rows(&self) -> usize { self.rows }
    pub fn cols(&self) -> usize { self.cols }
    pub fn blocks(&self) -> &[Q8Block] { &self.blocks }

    /// Plain f32 reference, not claimed bit-identical to vectorized Q8 x Q8 kernels.
    /// Layout X[batch, cols], W[rows, cols], output[batch, rows].
    pub fn mul_reference(&self, input: &[f32], cancel: &Cancellation) -> Result<Vec<f32>, ComputeError> {
        let batch = validate_input(input, self.cols)?;
        let len = batch.checked_mul(self.rows).ok_or(ComputeError::Shape)?;
        let mut out = vec![0.; len];
        for b in 0..batch {
            for row in 0..self.rows {
                cancel.check()?;
                let mut sum = 0.0f64;
                for (bi, block) in self.blocks[row * (self.cols/32)..(row+1) * (self.cols/32)].iter().enumerate() {
                    for j in 0..32 {
                        sum += (block.scale as f64) * (block.values[j] as f64) * (input[b*self.cols+bi*32+j] as f64);
                    }
                }
                let sum = sum as f32;
                if !sum.is_finite() { return Err(ComputeError::NonFinite); }
                out[b*self.rows+row] = sum;
            }
        }
        cancel.check()?;
        Ok(out)
    }

    /// GPU representation: [scale bits, eight packed signed-byte words] per block.
    /// 36 bytes/block are included in memory admission, rather than GGUF's 34.
    pub fn packed_words(&self) -> Vec<u32> {
        let mut out = Vec::with_capacity(self.blocks.len()*9);
        for block in &self.blocks {
            out.push(block.scale.to_bits());
            for bytes in block.values.chunks_exact(4) {
                out.push(u32::from_le_bytes([bytes[0] as u8, bytes[1] as u8, bytes[2] as u8, bytes[3] as u8]));
            }
        }
        out
    }
}

fn validate_input(input: &[f32], cols: usize) -> Result<usize, ComputeError> {
    if input.is_empty() || input.len() % cols != 0 { return Err(ComputeError::Shape); }
    if input.iter().any(|x| !x.is_finite()) { return Err(ComputeError::NonFinite); }
    Ok(input.len()/cols)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn signed_bytes_scales_and_batches() {
        let mut values = [0i8;32];
        values[0]=-128; values[1]=127; values[2]=-1; values[3]=1;
        let matrix=Q8Matrix::new(2,32,vec![Q8Block{scale:0.5,values},Q8Block{scale:-0.25,values}]).unwrap();
        let input=vec![1.;64];
        assert_eq!(matrix.mul_reference(&input,&Cancellation::default()).unwrap(),vec![-0.5,0.25,-0.5,0.25]);
        let words=matrix.packed_words();
        assert_eq!(words.len()*4,72);
        assert_eq!(words[1],u32::from_le_bytes([128,127,255,1]));
    }
    #[test] fn shape_and_finiteness_are_checked() {
        assert_eq!(Q8Matrix::new(1,33,vec![]).unwrap_err(),ComputeError::Shape);
        assert_eq!(Q8Matrix::new(usize::MAX,64,vec![]).unwrap_err(),ComputeError::Shape);
        assert_eq!(Q8Matrix::new(1,32,vec![Q8Block{scale:f32::NAN,values:[0;32]}]).unwrap_err(),ComputeError::NonFinite);
        let m=Q8Matrix::new(1,32,vec![Q8Block{scale:0.,values:[0;32]}]).unwrap();
        assert_eq!(m.mul_reference(&[1.;31],&Cancellation::default()),Err(ComputeError::Shape));
        assert_eq!(m.mul_reference(&[f32::INFINITY;32],&Cancellation::default()),Err(ComputeError::NonFinite));
    }
    #[test] fn cancellation_is_shared_and_no_partial_output_is_returned() {
        let m=Q8Matrix::new(1,32,vec![Q8Block{scale:1.,values:[1;32]}]).unwrap();
        let c=Cancellation::default(); let owned=c.clone(); owned.cancel();
        assert_eq!(m.mul_reference(&[1.;32],&c),Err(ComputeError::Cancelled));
    }
    #[test] fn cancellation_probe_observes_the_original_request() {
        let flag=Arc::new(AtomicBool::new(false));
        let original=flag.clone();
        let probe=Cancellation::with_probe(Arc::new(move || original.load(Ordering::Acquire)));
        assert_eq!(probe.check(),Ok(()));
        flag.store(true,Ordering::Release);
        assert_eq!(probe.clone().check(),Err(ComputeError::Cancelled));
    }
    #[test] fn cancellation_probe_is_checked_after_final_q8_row() {
        let matrix=Q8Matrix::new(1,32,vec![Q8Block{scale:1.,values:[1;32]}]).unwrap();
        let calls=Arc::new(std::sync::atomic::AtomicUsize::new(0));let counter=calls.clone();
        let cancel=Cancellation::with_probe(Arc::new(move || counter.fetch_add(1,Ordering::AcqRel)>=1));
        assert_eq!(matrix.mul_reference(&[1.;32],&cancel),Err(ComputeError::Cancelled));
        assert_eq!(calls.load(Ordering::Acquire),2);
    }
}
