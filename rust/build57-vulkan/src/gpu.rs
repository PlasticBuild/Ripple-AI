use super::{validate_input, Cancellation, ComputeError, Q4KMatrix, Q8Matrix};
use std::sync::{Arc, Mutex, atomic::{AtomicBool, AtomicU64, Ordering}, mpsc};
use std::time::{Duration, Instant};
use wgpu::util::DeviceExt;

#[derive(Debug, Clone)]
pub struct VulkanInfo {
    pub name: String,
    pub driver: String,
    pub device_type: String,
    pub software: bool,
    pub max_storage_buffer_bytes: u64,
    pub admitted_bytes: u64,
}

struct Budget { used: AtomicU64, cap: u64 }
struct Reservation { budget: Arc<Budget>, bytes: u64 }
impl Budget {
    fn reserve(self: &Arc<Self>, bytes: u64) -> Result<Reservation, ComputeError> {
        self.used.try_update(Ordering::AcqRel, Ordering::Acquire, |used| {
            used.checked_add(bytes).filter(|next| *next <= self.cap)
        }).map_err(|_| ComputeError::Budget)?;
        Ok(Reservation { budget: self.clone(), bytes })
    }
}
impl Drop for Reservation {
    fn drop(&mut self) { self.budget.used.fetch_sub(self.bytes, Ordering::AcqRel); }
}

pub struct VulkanMatrix {
    buffer: wgpu::Buffer,
    rows: usize,
    cols: usize,
    format: WeightFormat,
    reservation: Reservation,
}

#[derive(Clone, Copy)]
enum WeightFormat { Q8, Q4K }
impl VulkanMatrix {
    pub fn resident_bytes(&self) -> u64 { self.reservation.bytes }
}

/// Actual Vulkan compute, without a surface/browser/renderer.
/// Execute in an owned inference worker: a cooperative deadline cannot recover a
/// system driver hang or guarantee that a Vulkan driver call itself returns.
pub struct VulkanDevice {
    device: wgpu::Device,
    queue: wgpu::Queue,
    pipeline: wgpu::ComputePipeline,
    q4k_pipeline: wgpu::ComputePipeline,
    info: VulkanInfo,
    budget: Arc<Budget>,
    retired: Arc<AtomicBool>,
    last_error: Arc<Mutex<Option<String>>>,
    execution: Mutex<()>,
    max_dispatch: u32,
}

impl VulkanDevice {
    /// Software adapters are rejected unless explicitly admitted for a test.
    /// The same explicit test flag admits emulator drivers without a conformance
    /// version. Shipping calls keep both exceptions disabled.
    /// No environment variable can silently switch to OpenGL/DX12/software.
    pub fn open(admitted_bytes: u64, allow_software_test: bool) -> Result<Self, ComputeError> {
        if !(16_384..=4_294_967_296).contains(&admitted_bytes) { return Err(ComputeError::Budget); }
        let mut descriptor = wgpu::InstanceDescriptor::new_without_display_handle();
        descriptor.backends = wgpu::Backends::VULKAN;
        if allow_software_test {
            descriptor.flags |= wgpu::InstanceFlags::ALLOW_UNDERLYING_NONCOMPLIANT_ADAPTER;
            // API 36 Goldfish crashes while assigning Vulkan debug object names.
            // Explicit test mode skips labels while retaining validation flags.
            descriptor.flags.remove(wgpu::InstanceFlags::DEBUG);
            descriptor.flags.insert(wgpu::InstanceFlags::DISCARD_HAL_LABELS);
        }
        let instance = wgpu::Instance::new(descriptor);
        let adapters = pollster::block_on(instance.enumerate_adapters(wgpu::Backends::VULKAN));
        let enumerated_adapters = adapters.len();
        let adapter = adapters.into_iter().find(|a| {
            let i = a.get_info();
            i.backend == wgpu::Backend::Vulkan &&
                (matches!(i.device_type, wgpu::DeviceType::DiscreteGpu | wgpu::DeviceType::IntegratedGpu) ||
                 (allow_software_test && i.device_type == wgpu::DeviceType::Cpu))
        }).ok_or_else(|| ComputeError::Unavailable(format!(
            "No admitted Vulkan compute adapter (enumerated={enumerated_adapters}, explicit_test={allow_software_test})")))?;
        let ai = adapter.get_info();
        let limits = wgpu::Limits::default();
        if limits.max_compute_invocations_per_workgroup < 64 { return Err(ComputeError::Unavailable("Workgroup limit".into())); }
        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("Ripple Rust inference"), required_limits: limits,
            memory_hints: wgpu::MemoryHints::MemoryUsage, ..Default::default()
        })).map_err(|e| ComputeError::Unavailable(e.to_string()))?;
        let retired = Arc::new(AtomicBool::new(false));
        let last_error = Arc::new(Mutex::new(None));
        let retirement = retired.clone();
        let errors = last_error.clone();
        device.on_uncaptured_error(Arc::new(move |e| {
            retirement.store(true, Ordering::Release);
            if let Ok(mut error) = errors.lock() { *error = Some(e.to_string()); }
        }));
        let scope = device.push_error_scope(wgpu::ErrorFilter::Validation);
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Ripple Q8 matrix product"),
            source: wgpu::ShaderSource::Wgsl(include_str!("q8_matmul.wgsl").into()),
        });
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Ripple Q8 matrix product"), layout: None, module: &shader,
            entry_point: Some("main"), compilation_options: Default::default(), cache: None,
        });
        let q4k_shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Ripple Q4_K matrix product"),
            source: wgpu::ShaderSource::Wgsl(include_str!("q4k_matmul.wgsl").into()),
        });
        let q4k_pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Ripple Q4_K matrix product"), layout: None, module: &q4k_shader,
            entry_point: Some("main"), compilation_options: Default::default(), cache: None,
        });
        if let Some(error) = pollster::block_on(scope.pop()) { return Err(ComputeError::Device(error.to_string())); }
        let limits = device.limits();
        let info = VulkanInfo {
            name: ai.name, driver: ai.driver, device_type: format!("{:?}", ai.device_type),
            software: ai.device_type == wgpu::DeviceType::Cpu,
            max_storage_buffer_bytes: limits.max_storage_buffer_binding_size as u64,
            admitted_bytes,
        };
        let result = Self {
            device, queue, pipeline, q4k_pipeline, info, budget: Arc::new(Budget { used: AtomicU64::new(0), cap: admitted_bytes }),
            retired, last_error, execution: Mutex::new(()), max_dispatch: limits.max_compute_workgroups_per_dimension,
        };
        result.check()?;
        Ok(result)
    }

    pub fn info(&self) -> &VulkanInfo { &self.info }
    pub fn resident_bytes(&self) -> u64 { self.budget.used.load(Ordering::Acquire) }
    pub fn is_retired(&self) -> bool { self.retired.load(Ordering::Acquire) }
    fn check(&self) -> Result<(), ComputeError> {
        if self.is_retired() {
            let err = self.last_error.lock().map_err(|_| ComputeError::Retired)?;
            return Err(err.clone().map(ComputeError::Device).unwrap_or(ComputeError::Retired));
        }
        Ok(())
    }
    fn buffer_bytes(&self, count: usize) -> Result<u64, ComputeError> {
        let bytes = count.checked_mul(4).and_then(|n| u64::try_from(n).ok()).ok_or(ComputeError::Shape)?;
        if bytes == 0 || bytes > self.info.max_storage_buffer_bytes { return Err(ComputeError::Budget); }
        Ok(bytes)
    }

    /// Reusable quantized weights stay on Vulkan; no full f32 dequantization.
    pub fn upload(&self, matrix: &Q8Matrix, cancel: &Cancellation) -> Result<VulkanMatrix, ComputeError> {
        cancel.check()?; self.check()?;
        if matrix.rows().checked_mul(matrix.cols()).filter(|v| *v <= u32::MAX as usize).is_none() {
            return Err(ComputeError::Shape);
        }
        let words_len = matrix.blocks().len().checked_mul(9).ok_or(ComputeError::Shape)?;
        let bytes = self.buffer_bytes(words_len)?;
        let reservation = self.budget.reserve(bytes)?;
        let words = matrix.packed_words();
        let bytes = word_bytes(&words);
        cancel.check()?;
        let buffer = self.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("Ripple quantized weights"), contents: &bytes, usage: wgpu::BufferUsages::STORAGE,
        });
        self.check()?; cancel.check()?;
        Ok(VulkanMatrix { buffer, rows: matrix.rows(), cols: matrix.cols(), format: WeightFormat::Q8, reservation })
    }

    /// Upload exactly 144 GGUF bytes per Q4_K block; scales and nibbles stay packed.
    pub fn upload_q4k(&self, matrix: &Q4KMatrix, cancel: &Cancellation) -> Result<VulkanMatrix, ComputeError> {
        cancel.check()?; self.check()?;
        if matrix.rows().checked_mul(matrix.cols()).filter(|v| *v <= u32::MAX as usize).is_none() {
            return Err(ComputeError::Shape);
        }
        let bytes = self.buffer_bytes(matrix.raw_bytes().len() / 4)?;
        let reservation = self.budget.reserve(bytes)?;
        cancel.check()?;
        let buffer = self.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("Ripple raw Q4_K weights"), contents: matrix.raw_bytes(), usage: wgpu::BufferUsages::STORAGE,
        });
        self.check()?; cancel.check()?;
        Ok(VulkanMatrix {
            buffer, rows: matrix.rows(), cols: matrix.cols(), format: WeightFormat::Q4K, reservation,
        })
    }

    pub fn mul(&self, matrix: &VulkanMatrix, input: &[f32], cancel: &Cancellation,
               deadline: Instant) -> Result<Vec<f32>, ComputeError> {
        cancel.check()?; self.check()?;
        if !Arc::ptr_eq(&matrix.reservation.budget, &self.budget) { return Err(ComputeError::Shape); }
        let batch = validate_input(input, matrix.cols)?;
        let out_len = batch.checked_mul(matrix.rows).ok_or(ComputeError::Shape)?;
        if batch > self.max_dispatch as usize || matrix.rows.div_ceil(64) > self.max_dispatch as usize ||
            input.len() > u32::MAX as usize || out_len > u32::MAX as usize { return Err(ComputeError::Shape); }
        let input_bytes = self.buffer_bytes(input.len())?;
        let output_bytes = self.buffer_bytes(out_len)?;
        let scratch_bytes = input_bytes.checked_add(output_bytes.checked_mul(2).ok_or(ComputeError::Shape)?)
            .and_then(|n| n.checked_add(16)).ok_or(ComputeError::Shape)?;
        let _serialized = loop {
            cancel.check()?;
            if Instant::now() >= deadline { return Err(ComputeError::Deadline); }
            match self.execution.try_lock() {
                Ok(lock) => break lock,
                Err(std::sync::TryLockError::WouldBlock) => std::thread::sleep(Duration::from_millis(1)),
                Err(_) => return Err(ComputeError::Retired),
            }
        };
        self.check()?;
        let _scratch = self.budget.reserve(scratch_bytes)?;
        let input_data = word_bytes(&input.iter().map(|n| n.to_bits()).collect::<Vec<_>>());
        let xb = self.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("Ripple activations"), contents: &input_data, usage: wgpu::BufferUsages::STORAGE,
        });
        let out = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Ripple output"), size: output_bytes,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC, mapped_at_creation: false,
        });
        let readback = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Ripple readback"), size: output_bytes,
            usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ, mapped_at_creation: false,
        });
        let shape = word_bytes(&[matrix.rows as u32, matrix.cols as u32, batch as u32, 0]);
        let uniform = self.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("Ripple shape"), contents: &shape, usage: wgpu::BufferUsages::UNIFORM,
        });
        let pipeline = match matrix.format {
            WeightFormat::Q8 => &self.pipeline,
            WeightFormat::Q4K => &self.q4k_pipeline,
        };
        let group = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Ripple quantized bindings"), layout: &pipeline.get_bind_group_layout(0),
            entries: &[
                wgpu::BindGroupEntry { binding:0, resource:matrix.buffer.as_entire_binding() },
                wgpu::BindGroupEntry { binding:1, resource:xb.as_entire_binding() },
                wgpu::BindGroupEntry { binding:2, resource:out.as_entire_binding() },
                wgpu::BindGroupEntry { binding:3, resource:uniform.as_entire_binding() },
            ],
        });
        let mut encoder = self.device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label:Some("Ripple inference operation") });
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor { label:Some("Ripple quantized Vulkan"), timestamp_writes:None });
            pass.set_pipeline(pipeline); pass.set_bind_group(0, &group, &[]);
            pass.dispatch_workgroups(matrix.rows.div_ceil(64) as u32, batch as u32, 1);
        }
        encoder.copy_buffer_to_buffer(&out, 0, &readback, 0, output_bytes);
        cancel.check()?;
        if Instant::now() >= deadline { return Err(ComputeError::Deadline); }
        self.queue.submit([encoder.finish()]);
        let (tx, rx) = mpsc::sync_channel(1);
        readback.slice(..).map_async(wgpu::MapMode::Read, move |result| { let _ = tx.send(result); });
        loop {
            let status = cancel.check().and_then(|_| {
                if Instant::now() >= deadline { Err(ComputeError::Deadline) } else { self.check() }
            });
            if let Err(error) = status {
                // Submitted work cannot be reused/retried until its worker is retired.
                self.retired.store(true, Ordering::Release);
                return Err(error);
            }
            if let Err(error) = self.device.poll(wgpu::PollType::Poll) {
                self.retired.store(true, Ordering::Release);
                return Err(ComputeError::Device(error.to_string()));
            }
            match rx.try_recv() {
                Ok(Ok(())) => break,
                Ok(Err(error)) => {
                    self.retired.store(true, Ordering::Release);
                    return Err(ComputeError::Device(error.to_string()));
                },
                Err(mpsc::TryRecvError::Disconnected) => { self.retired.store(true, Ordering::Release); return Err(ComputeError::Retired); },
                Err(mpsc::TryRecvError::Empty) => std::thread::sleep(Duration::from_millis(1)),
            }
        }
        let data = readback.slice(..).get_mapped_range().map_err(|error| {
            self.retired.store(true, Ordering::Release);
            ComputeError::Device(error.to_string())
        })?;
        let values: Vec<f32> = data.chunks_exact(4).map(|b| f32::from_le_bytes(b.try_into().unwrap())).collect();
        drop(data); readback.unmap();
        cancel.check()?; self.check()?;
        if Instant::now() >= deadline { return Err(ComputeError::Deadline); }
        if values.len() != out_len || values.iter().any(|x| !x.is_finite()) { return Err(ComputeError::NonFinite); }
        Ok(values)
    }
}

fn word_bytes(words: &[u32]) -> Vec<u8> { words.iter().flat_map(|n| n.to_le_bytes()).collect() }

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn admission_is_atomic_and_released_on_drop() {
        let budget=Arc::new(Budget{used:AtomicU64::new(0),cap:64});
        let one=budget.reserve(48).unwrap();
        assert!(matches!(budget.reserve(17),Err(ComputeError::Budget)));
        assert_eq!(budget.used.load(Ordering::Acquire),48);
        drop(one);
        assert_eq!(budget.used.load(Ordering::Acquire),0);
        assert!(budget.reserve(u64::MAX).is_err());
    }
}
