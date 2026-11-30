//! Explicit, per-engine Vulkan execution. Preparation happens once at model load.
//! Unsupported tensor formats retain the selected Rust CPU implementation.

use std::{fmt, sync::{Arc, atomic::{AtomicU64, AtomicUsize, Ordering}}};
use candle_core::{DType, Device, Result, Tensor};
use candle_core::quantized::{GgmlDType, QTensor};
use mistralrs_quant::{IsqPlanParams, IsqRequest, IsqType, QuantLayerTransform,
    QuantMethod, QuantMethodConfig, QuantizeOntoGuard, QuantizedSerde};
use ripple_vulkan::{Cancellation, ComputeError, Q4KMatrix, Q8Block, Q8Matrix, VulkanDevice, VulkanMatrix};
pub use crate::execution::{ExecutionLease, RequestExecutionSlot};

pub struct VulkanLayers {
    device: Arc<VulkanDevice>,
    slot: Arc<RequestExecutionSlot>,
    prepared: AtomicUsize,
    cpu: AtomicUsize,
    budget_cpu: AtomicUsize,
    completed: Arc<CompletedWork>,
}
#[derive(Default)]
struct CompletedWork { products: AtomicU64, batch_rows: AtomicU64 }
impl VulkanLayers {
    pub fn new(device: Arc<VulkanDevice>, slot: Arc<RequestExecutionSlot>) -> Self {
        Self { device, slot, prepared: AtomicUsize::new(0), cpu: AtomicUsize::new(0), budget_cpu: AtomicUsize::new(0),
            completed: Arc::new(CompletedWork::default()) }
    }
    pub fn layer_counts(&self) -> (usize, usize) {
        (self.prepared.load(Ordering::Acquire), self.cpu.load(Ordering::Acquire))
    }
    pub fn is_retired(&self) -> bool { self.device.is_retired() }
    /// Layers deliberately kept on CPU at load because GPU weight/scratch
    /// admission failed. This never retries a submitted GPU product on CPU.
    pub fn budget_cpu_layers(&self) -> usize { self.budget_cpu.load(Ordering::Acquire) }
    /// Successful GPU products and their total independent batch rows. Read at
    /// joined request boundaries; preparation/embedding lookup do not increment.
    pub fn completed_work(&self) -> (u64,u64) {
        (self.completed.products.load(Ordering::Acquire),self.completed.batch_rows.load(Ordering::Acquire))
    }
}

fn compute_error(error: ComputeError) -> candle_core::Error { candle_core::Error::msg(error) }

fn admitted_batch_limit(rows:usize,cols:usize,free:u64,binding:u64)->Result<usize> {
    let input=u64::try_from(cols).ok().and_then(|n|n.checked_mul(4));
    let output=u64::try_from(rows).ok().and_then(|n|n.checked_mul(4));
    let (Some(input),Some(output))=(input,output) else { candle_core::bail!("Vulkan activation size overflow"); };
    if input==0 || output==0 { candle_core::bail!("Vulkan activation has an empty dimension"); }
    let scratch=input.checked_add(output.checked_mul(2).ok_or_else(||compute_error(ComputeError::Budget))?)
        .ok_or_else(||compute_error(ComputeError::Budget))?;
    let limit=(binding/input).min(binding/output).min(free.saturating_sub(16)/scratch).min(256);
    if limit==0 { return Err(compute_error(ComputeError::Budget)); }
    Ok(limit as usize)
}

fn q8_matrix(tensor: &QTensor) -> Result<Q8Matrix> {
    let (rows, cols) = tensor.shape().dims2()?;
    if tensor.dtype() != GgmlDType::Q8_0 || cols % 32 != 0 { candle_core::bail!("unsupported Vulkan tensor format"); }
    let count = rows.checked_mul(cols / 32).ok_or_else(|| candle_core::Error::msg("Q8 shape overflow"))?;
    let bytes = tensor.data()?;
    if count.checked_mul(34) != Some(bytes.len()) { candle_core::bail!("Q8 byte count does not match its shape"); }
    let mut blocks = Vec::with_capacity(count);
    for chunk in bytes.chunks_exact(34) {
        let scale = half::f16::from_bits(u16::from_le_bytes([chunk[0],chunk[1]])).to_f32();
        let mut values = [0i8;32];
        for (value, byte) in values.iter_mut().zip(&chunk[2..]) { *value = *byte as i8; }
        blocks.push(Q8Block { scale, values });
    }
    Q8Matrix::new(rows,cols,blocks).map_err(compute_error)
}

// Q4_0 has exact signed four-bit values; widen storage without requantizing weights.
fn q4_0_matrix(tensor: &QTensor) -> Result<Q8Matrix> {
    let (rows, cols) = tensor.shape().dims2()?;
    if tensor.dtype() != GgmlDType::Q4_0 { candle_core::bail!("expected Q4_0 weights"); }
    q4_0_bytes(rows, cols, &tensor.data()?)
}

fn q4_0_bytes(rows: usize, cols: usize, bytes: &[u8]) -> Result<Q8Matrix> {
    if rows == 0 || cols == 0 || cols % 32 != 0 { candle_core::bail!("invalid Q4_0 matrix shape"); }
    let count = rows.checked_mul(cols / 32).ok_or_else(|| candle_core::Error::msg("Q4_0 shape overflow"))?;
    if count.checked_mul(18) != Some(bytes.len()) { candle_core::bail!("Q4_0 byte count does not match its shape"); }
    let mut blocks = Vec::with_capacity(count);
    for chunk in bytes.chunks_exact(18) {
        let scale = half::f16::from_bits(u16::from_le_bytes([chunk[0], chunk[1]])).to_f32();
        let mut values = [0i8; 32];
        for (j, byte) in chunk[2..].iter().enumerate() {
            values[j] = (byte & 15) as i8 - 8;
            values[j + 16] = (byte >> 4) as i8 - 8;
        }
        blocks.push(Q8Block { scale, values });
    }
    Q8Matrix::new(rows, cols, blocks).map_err(compute_error)
}

fn uploaded_weight_bytes(dtype: GgmlDType, rows: usize, cols: usize) -> Result<u64> {
    let (width, bytes) = match dtype {
        GgmlDType::Q4_0 | GgmlDType::Q8_0 => (32, 36),
        GgmlDType::Q4K => (256, 144),
        _ => candle_core::bail!("unsupported Vulkan tensor format"),
    };
    if rows == 0 || cols == 0 || cols % width != 0 { candle_core::bail!("invalid Vulkan weight shape"); }
    rows.checked_mul(cols / width).and_then(|n| n.checked_mul(bytes)).and_then(|n| u64::try_from(n).ok())
        .ok_or_else(|| candle_core::Error::msg("Vulkan weight size overflow"))
}

impl QuantLayerTransform for VulkanLayers {
    fn prepare(&self, layer: Arc<dyn QuantMethod>) -> Result<Arc<dyn QuantMethod>> {
        let execution = self.slot.current().map_err(candle_core::Error::msg)?;
        execution.check().map_err(candle_core::Error::msg)?;
        let cancellation = Cancellation::with_probe(self.slot.stop_probe());
        if let Some(tensor) = layer.get_qtensor().filter(|t| matches!(t.dtype(),GgmlDType::Q4_0|GgmlDType::Q8_0|GgmlDType::Q4K) && t.shape().rank() == 2) {
            // Bias remains in the CPU implementation until a matching GPU bias path is tested.
            if !layer.has_bias() && matches!(tensor.device(),Device::Cpu) {
                let (rows,cols)=tensor.shape().dims2()?;
                let bytes = uploaded_weight_bytes(tensor.dtype(), rows, cols)?;
                // Reserve activation/output/readback capacity before uploading
                // weights. Unsupported large bindings remain explicit CPU layers.
                const SCRATCH_RESERVE:u64=64*1024*1024;
                let fits = bytes <= self.device.info().max_storage_buffer_bytes &&
                    admitted_batch_limit(rows,cols,SCRATCH_RESERVE,self.device.info().max_storage_buffer_bytes).is_ok() &&
                    self.device.resident_bytes().checked_add(bytes)
                        .and_then(|total|total.checked_add(SCRATCH_RESERVE))
                        .is_some_and(|total|total<=self.device.info().admitted_bytes);
                if !fits {
                    self.budget_cpu.fetch_add(1,Ordering::AcqRel);
                    self.cpu.fetch_add(1,Ordering::AcqRel);
                    return Ok(layer);
                }
                let resident = match tensor.dtype() {
                    GgmlDType::Q4_0 => self.device.upload(&q4_0_matrix(&tensor)?,&cancellation),
                    GgmlDType::Q8_0 => self.device.upload(&q8_matrix(&tensor)?,&cancellation),
                    GgmlDType::Q4K => {
                        let matrix=Q4KMatrix::new(rows,cols,tensor.data()?.into_owned()).map_err(compute_error)?;
                        self.device.upload_q4k(&matrix,&cancellation)
                    }
                    _ => unreachable!(),
                };
                let resident = match resident {
                    Ok(matrix)=>matrix,
                    Err(ComputeError::Budget)=>{
                        execution.check().map_err(candle_core::Error::msg)?;
                        self.budget_cpu.fetch_add(1,Ordering::AcqRel);
                        self.cpu.fetch_add(1,Ordering::AcqRel);
                        return Ok(layer);
                    }
                    Err(error)=>return Err(compute_error(error)),
                };
                execution.check().map_err(candle_core::Error::msg)?;
                self.prepared.fetch_add(1,Ordering::AcqRel);
                return Ok(Arc::new(VulkanLinear { inner:layer, device:self.device.clone(),
                    slot:self.slot.clone(), completed:self.completed.clone(), matrix:resident, rows,cols }));
            }
        }
        self.cpu.fetch_add(1,Ordering::AcqRel);
        Ok(layer)
    }
}

struct VulkanLinear {
    // Retained CPU reference is deliberate for initial validation/serialization.
    // It is included in memory measurements; this is not a memory-reduction claim.
    inner: Arc<dyn QuantMethod>,
    device: Arc<VulkanDevice>,
    slot: Arc<RequestExecutionSlot>,
    completed: Arc<CompletedWork>,
    matrix: VulkanMatrix,
    rows: usize, cols: usize,
}
impl fmt::Debug for VulkanLinear {
    fn fmt(&self,f:&mut fmt::Formatter<'_>)->fmt::Result {
        f.debug_struct("VulkanLinear").field("rows",&self.rows).field("cols",&self.cols)
            .field("resident_bytes",&self.matrix.resident_bytes()).finish()
    }
}
impl QuantizedSerde for VulkanLinear { fn name(&self)->&'static str { "ripple-vulkan-quantized" } }
impl QuantMethod for VulkanLinear {
    fn new(_:QuantMethodConfig)->Result<Self> { candle_core::bail!("Vulkan linear requires prepared weights and an explicit execution slot"); }
    fn dequantize_w(&self)->Result<Tensor> { self.inner.dequantize_w() }
    fn embedding_forward(&self,ids:&Tensor,out:mistralrs_quant::EmbeddingOutput)->Result<Tensor> {
        // GGUF can use this same prepared matrix for token lookup and a tied
        // output projection. Lookup stays on CPU; its matrix products use GPU.
        let execution=self.slot.current().map_err(candle_core::Error::msg)?;
        execution.check().map_err(candle_core::Error::msg)?;
        let output=self.inner.embedding_forward(ids,out)?;
        execution.check().map_err(candle_core::Error::msg)?;
        Ok(output)
    }
    fn forward_raw(&self,input:&Tensor)->Result<Tensor> {
        let execution=self.slot.current().map_err(candle_core::Error::msg)?;
        execution.check().map_err(candle_core::Error::msg)?;
        if !matches!(input.device(),Device::Cpu) || input.dtype()!=DType::F32 || input.rank()==0 {
            candle_core::bail!("Vulkan linear expects an F32 CPU activation");
        }
        let mut shape=input.dims().to_vec();
        if shape.last()!=Some(&self.cols) { candle_core::bail!("Vulkan activation width mismatch"); }
        let flat=input.flatten_all()?.to_vec1::<f32>()?;
        execution.check().map_err(candle_core::Error::msg)?;
        let cancellation=Cancellation::with_probe(self.slot.stop_probe());
        // Default non-paged inference can prefill all 4096 tokens at once.
        // Tile independent matrix-product batches without changing the model's
        // attention sequence, weight residency, or request ownership.
        let free=self.device.info().admitted_bytes.saturating_sub(self.device.resident_bytes());
        let batch=admitted_batch_limit(self.rows,self.cols,free,self.device.info().max_storage_buffer_bytes)?;
        let input_tile=batch.checked_mul(self.cols).ok_or_else(||compute_error(ComputeError::Shape))?;
        let output_len=(flat.len()/self.cols).checked_mul(self.rows).ok_or_else(||compute_error(ComputeError::Shape))?;
        let mut values=Vec::with_capacity(output_len);
        for tile in flat.chunks(input_tile) {
            execution.check().map_err(candle_core::Error::msg)?;
            let output=self.device.mul(&self.matrix,tile,&cancellation,execution.deadline).map_err(compute_error)?;
            self.completed.products.fetch_add(1,Ordering::AcqRel);
            self.completed.batch_rows.fetch_add((tile.len()/self.cols) as u64,Ordering::AcqRel);
            values.extend(output);
        }
        if values.len()!=output_len { candle_core::bail!("Vulkan tiled output shape mismatch"); }
        execution.check().map_err(candle_core::Error::msg)?;
        *shape.last_mut().unwrap()=self.rows;
        Tensor::from_vec(values,shape,&Device::Cpu)
    }
    // None deliberately prevents CPU direct-QTensor fusion from bypassing Vulkan.
    fn get_qtensor(&self)->Option<Arc<QTensor>> { None }
    fn quantized_act_type(&self)->Option<DType> { Some(DType::F32) }
    fn dtype_and_device(&self)->(DType,Device) { (DType::F32,Device::Cpu) }
    fn plan_isq(&self,request:&IsqRequest)->Result<IsqPlanParams> { self.inner.plan_isq(request) }
    fn add_delta_w(&self,_:&Tensor)->Result<Arc<dyn QuantMethod>> { candle_core::bail!("Reload before changing prepared Vulkan weights"); }
    fn apply_isq(self:Arc<Self>,_:Option<IsqType>,_:Device,_:&AtomicUsize,_:Option<Vec<f32>>,_:QuantizeOntoGuard)->Result<Arc<dyn QuantMethod>> {
        candle_core::bail!("Reload before requantizing prepared Vulkan weights");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{CancelHandle,RequestContext};
    use std::time::{Duration,Instant};
    fn q4_fixture(rows: usize, cols: usize) -> Vec<u8> {
        let scales = [0x0000u16, 0x8000, 0x0001, 0x03ff, 0x0400, 0x3800, 0xbc00, 0x4400];
        let mut bytes = Vec::new();
        for block in 0..rows * (cols / 32) {
            bytes.extend_from_slice(&scales[block % scales.len()].to_le_bytes());
            for j in 0..16 { bytes.push(((j + block) % 16) as u8 | (((15 - j + block) % 16) as u8) << 4); }
        }
        bytes
    }

    #[test] fn q4_0_widening_preserves_every_dequantized_nibble_and_scale() {
        let raw = q4_fixture(4, 64);
        let matrix = q4_0_bytes(4, 64, &raw).unwrap();
        let tensor = candle_core::quantized::ggml_file::qtensor_from_ggml(
            GgmlDType::Q4_0, &raw, vec![4, 64], &Device::Cpu).unwrap();
        let cpu = tensor.dequantize(&Device::Cpu).unwrap().flatten_all().unwrap().to_vec1::<f32>().unwrap();
        let widened = matrix.blocks().iter().flat_map(|b| b.values.iter().map(move |&v| v as f32 * b.scale)).collect::<Vec<_>>();
        assert_eq!(cpu.iter().map(|v| v.to_bits()).collect::<Vec<_>>(), widened.iter().map(|v| v.to_bits()).collect::<Vec<_>>());
        assert_eq!(matrix.packed_words().len() * 4, 8 * 36);
        for column in 0..64 {
            let mut x = vec![0.0f32; 64]; x[column] = 1.0;
            let product = matrix.mul_reference(&x, &Cancellation::default()).unwrap();
            for row in 0..4 { assert_eq!(product[row], cpu[row * 64 + column]); }
        }
    }

    #[test] fn q4_0_widening_refuses_bad_shapes_lengths_and_nonfinite_scales() {
        for (rows, cols, raw) in [(0,32,vec![]), (1,0,vec![]), (1,31,vec![0;18]),
            (1,32,vec![0;17]), (1,32,vec![0;19]), (usize::MAX,64,vec![])] {
            assert!(q4_0_bytes(rows, cols, &raw).is_err());
        }
        for bits in [0x7c00u16, 0xfc00, 0x7e00] {
            let mut raw=vec![0u8;18]; raw[..2].copy_from_slice(&bits.to_le_bytes());
            assert!(q4_0_bytes(1,32,&raw).is_err());
        }
    }

    #[test] fn q4_0_admission_counts_fully_expanded_gpu_allocation() {
        assert_eq!(uploaded_weight_bytes(GgmlDType::Q4_0, 1024, 1024).unwrap(), 1024 * 32 * 36);
        assert_eq!(uploaded_weight_bytes(GgmlDType::Q4_0, 1, 32).unwrap(), 36);
        assert_eq!(uploaded_weight_bytes(GgmlDType::Q8_0, 1, 32).unwrap(), 36);
        assert_eq!(uploaded_weight_bytes(GgmlDType::Q4K, 1, 256).unwrap(), 144);
        assert!(uploaded_weight_bytes(GgmlDType::Q4_0, usize::MAX, 64).is_err());
        assert!(uploaded_weight_bytes(GgmlDType::Q4_0, 1, 33).is_err());
        assert!(uploaded_weight_bytes(GgmlDType::Q5_0, 1, 32).is_err());
    }

    #[test]
    #[ignore = "requires an explicitly owned physical Vulkan device"]
    fn q4_0_upload_matches_rust_cpu_on_vulkan() {
        let gpu = VulkanDevice::open(64 * 1024 * 1024, false).unwrap();
        for (rows, cols, batch) in [(1,32,1), (65,64,3), (17,1024,8)] {
            let raw=q4_fixture(rows,cols);
            let matrix=q4_0_bytes(rows,cols,&raw).unwrap();
            let cpu=candle_core::quantized::ggml_file::qtensor_from_ggml(GgmlDType::Q4_0,&raw,
                vec![rows,cols],&Device::Cpu).unwrap().dequantize(&Device::Cpu).unwrap();
            let x=(0..batch*cols).map(|i| ((i*37%101) as f32-50.0)/32.0).collect::<Vec<_>>();
            let expected=Tensor::from_vec(x.clone(),(batch,cols),&Device::Cpu).unwrap()
                .matmul(&cpu.t().unwrap()).unwrap().flatten_all().unwrap().to_vec1::<f32>().unwrap();
            let cancel=Cancellation::default();
            let resident=gpu.upload(&matrix,&cancel).unwrap();
            assert_eq!(resident.resident_bytes(),uploaded_weight_bytes(GgmlDType::Q4_0,rows,cols).unwrap());
            let actual=gpu.mul(&resident,&x,&cancel,Instant::now()+Duration::from_secs(10)).unwrap();
            assert_eq!(actual.len(),expected.len());
            for (a,e) in actual.into_iter().zip(expected) {
                assert!((a-e).abs()<=3e-4+2e-5*e.abs(), "GPU {a} vs CPU {e}");
            }
            let cancelled=Cancellation::default(); cancelled.cancel();
            assert_eq!(gpu.mul(&resident,&x,&cancelled,Instant::now()+Duration::from_secs(1)).unwrap_err(), ComputeError::Cancelled);
            assert_eq!(gpu.mul(&resident,&x,&cancel,Instant::now()).unwrap_err(), ComputeError::Deadline);
            drop(resident); assert_eq!(gpu.resident_bytes(),0); assert!(!gpu.is_retired());
        }
    }

    #[test] fn quality_full_context_prefill_uses_bounded_independent_tiles() {
        let batch=admitted_batch_limit(10752,2048,64*1024*1024,128*1024*1024).unwrap();
        assert_eq!(batch,256);
        assert!(batch*(2048+2*10752)*4+16<=64*1024*1024);
        assert!(batch*10752*4<=128*1024*1024);
        assert!(4096usize.div_ceil(batch)>1);
    }
    #[test] fn batch_admission_obeys_binding_and_actual_free_memory() {
        assert_eq!(admitted_batch_limit(100,20,16+880*3,1<<20).unwrap(),3);
        assert_eq!(admitted_batch_limit(100,20,1<<20,800).unwrap(),2);
        assert!(admitted_batch_limit(100,20,16+879,1<<20).is_err());
        assert!(admitted_batch_limit(100,20,1<<20,399).is_err());
        assert!(admitted_batch_limit(0,20,1<<20,1<<20).is_err());
    }
    #[test] fn lease_requires_join_and_shares_cancellation() {
        let slot=Arc::new(RequestExecutionSlot::default());
        let context=RequestContext {request_id:1,cancellation:CancelHandle::default(),deadline:Instant::now()+Duration::from_secs(5)};
        assert!(slot.current().is_err());
        let lease=slot.install(&context).unwrap();
        assert!(slot.install(&context).is_err());
        let execution=slot.current().unwrap(); let probe=Cancellation::with_probe(slot.stop_probe());
        context.cancellation.cancel();
        assert!(execution.check().is_err()); assert_eq!(probe.check(),Err(ComputeError::Cancelled));
        lease.retire().unwrap(); assert!(slot.current().is_err());
    }
    #[test] fn dropping_an_unjoined_lease_revokes_and_blocks_reuse() {
        let slot=Arc::new(RequestExecutionSlot::default());
        let context=RequestContext {request_id:2,cancellation:CancelHandle::default(),deadline:Instant::now()+Duration::from_secs(5)};
        drop(slot.install(&context).unwrap());
        assert!(context.cancellation.is_cancelled());
        let next=RequestContext {request_id:3,cancellation:CancelHandle::default(),deadline:Instant::now()+Duration::from_secs(5)};
        assert!(slot.install(&next).is_err());
    }
}
