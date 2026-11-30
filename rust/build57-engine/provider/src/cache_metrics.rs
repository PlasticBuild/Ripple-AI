//! Observational standard-attention KV accounting. No cache representation changes.
//!
//! Tensor payload is the current live K/V view. Backing length/capacity counts
//! unique CPU Vec allocations retained by those views, including unused slots.
//! Neither is RSS: model weights, recurrent state, scratch, allocator rounding,
//! tensor/Arc metadata, and this observer's own small metadata are excluded.
use std::{collections::HashSet, sync::Mutex};

use candle_core::{CpuStorage, DType, Result, Storage, Tensor};
use mistralrs::{core::{EitherCache, Pipeline}, CacheTransform};

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct StandardAttentionStorage {
    pub layers: usize,
    pub live_vectors: usize,
    pub live_numeric_bytes: usize,
    pub tensor_payload_bytes: usize,
    pub unique_backing_length_bytes: usize,
    pub unique_backing_capacity_bytes: usize,
    pub backing_allocations: usize,
    pub tensors: Vec<StandardAttentionTensorStorage>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StandardAttentionTensorStorage {
    pub layer: usize,
    pub kind: &'static str,
    /// None after reset: absence of a tensor does not establish its future dtype.
    pub dtype: Option<&'static str>,
    pub shape: Option<[usize; 4]>,
    pub current_sequence_len: usize,
    pub live_vectors: usize,
    pub live_numeric_bytes: usize,
    pub tensor_payload_bytes: usize,
    /// Per-view backing rows can alias; aggregate unique_* fields deduplicate.
    pub backing_length_bytes: usize,
    pub backing_capacity_bytes: usize,
    pub backing_counted_once: bool,
}

/// Retains only the existing cache Arc before engine creation. Never clone the
/// HybridCache or read tensor values. The engine owner samples after terminal
/// generation and again only after the ordered request-reset acknowledgement.
#[derive(Default)]
pub struct StandardCacheObserver {
    cache: Mutex<Option<EitherCache>>,
}

impl CacheTransform for StandardCacheObserver {
    fn prepare(&self, pipeline: &mut dyn Pipeline) -> Result<()> {
        let metadata = pipeline.get_metadata();
        if !pipeline.device().is_cpu() || !pipeline.cache().is_hybrid()
            || metadata.no_kv_cache || metadata.cache_config.is_some()
            || metadata.cache_engine.is_some() || metadata.sliding_window.is_some()
        {
            candle_core::bail!("standard cache accounting requires CPU non-paged hybrid attention");
        }
        let handle = pipeline.cache().clone(); // EitherCache::Hybrid clones its Arc only.
        let mut current = self.cache.lock()
            .map_err(|_| candle_core::Error::msg("standard cache observer poisoned"))?;
        if current.is_some() {
            candle_core::bail!("standard cache observer was already prepared");
        }
        *current = Some(handle);
        Ok(())
    }
}

impl StandardCacheObserver {
    pub fn snapshot(&self) -> Result<StandardAttentionStorage> {
        let handle = self.cache.lock()
            .map_err(|_| candle_core::Error::msg("standard cache observer poisoned"))?;
        let Some(EitherCache::Hybrid(cache)) = handle.as_ref() else {
            candle_core::bail!("standard cache observer was not prepared");
        };
        let cache = cache.lock()
            .map_err(|_| candle_core::Error::msg("standard hybrid cache poisoned"))?;
        let mut storage = StorageAccumulator::default();
        for (layer, state) in cache.caches.iter().enumerate() {
            let Some(kv) = state.as_kv_cache() else { continue };
            storage.total.layers = add(storage.total.layers, 1)?;
            let sequence = kv.current_seq_len();
            let window = kv.rotating_window();
            // These public methods make narrow Tensor aliases only. Pinned
            // Candle Tensor::narrow shares the same storage Arc; no numeric
            // history is copied, made contiguous, downloaded, or dequantized.
            let key = kv.k()?;
            let value = kv.v()?;
            if key.is_some() != value.is_some() {
                candle_core::bail!("standard K/V storage presence differs");
            }
            for (kind, tensor) in [("key", key.as_ref()), ("value", value.as_ref())] {
                storage.record(layer, kind, sequence, window, tensor)?;
            }
        }
        if storage.total.layers == 0 {
            candle_core::bail!("standard cache observer found no attention layers");
        }
        Ok(storage.total)
    }
}

#[derive(Default)]
struct StorageAccumulator {
    total: StandardAttentionStorage,
    // The cache lock retains every backing allocation throughout this snapshot.
    // Nonempty CPU Vec base pointers therefore identify actual shared storage,
    // including Tensor aliases with different tensor IDs/layouts. Never emit it.
    counted: HashSet<usize>,
}

impl StorageAccumulator {
    fn record(&mut self, layer: usize, kind: &'static str, sequence: usize,
              window: Option<usize>, tensor: Option<&Tensor>) -> Result<()> {
        let Some(tensor) = tensor else {
            if sequence != 0 { candle_core::bail!("nonempty standard cache has no tensor"); }
            self.total.tensors.push(StandardAttentionTensorStorage {
                layer, kind, dtype: None, shape: None, current_sequence_len: 0,
                live_vectors: 0, live_numeric_bytes: 0, tensor_payload_bytes: 0,
                backing_length_bytes: 0, backing_capacity_bytes: 0, backing_counted_once: false,
            });
            return Ok(());
        };
        let (batch, heads, tokens, dimension) = tensor.dims4()?;
        // Sliding-window layers retain only the last min(sequence, window) tokens; their
        // current data view is that narrowed window, so full-sequence equality is wrong there.
        let retained = window.map_or(sequence, |limit| sequence.min(limit));
        if batch != 1 || heads == 0 || dimension == 0 || tokens != retained {
            // Layout facts only; never tensor contents. Carried in the error for diagnosis.
            candle_core::bail!("standard cache accounting requires one coherent [1,head,retained,dimension] tensor (layer {layer} {kind} observed [{batch},{heads},{tokens},{dimension}] sequence {sequence} window {window:?} dtype {:?} contiguous {})",
                tensor.dtype(), tensor.is_contiguous());
        }
        let (dtype, width) = match tensor.dtype() {
            DType::F16 => ("f16", 2), DType::F32 => ("f32", 4),
            _ => candle_core::bail!("standard cache accounting supports actual F16/F32 storage only"),
        };
        // Live vectors are the retained tokens, which a sliding window caps below sequence.
        let live_vectors = mul(mul(batch, heads)?, retained)?;
        let live_numeric_bytes = mul(mul(live_vectors, dimension)?, width)?;
        let tensor_payload_bytes = mul(tensor.elem_count(), width)?;
        let (backing, _) = tensor.storage_and_layout();
        let (pointer, length, capacity) = match &*backing {
            Storage::Cpu(CpuStorage::F16(values)) if dtype == "f16" =>
                (values.as_ptr() as usize, values.len(), values.capacity()),
            Storage::Cpu(CpuStorage::F32(values)) if dtype == "f32" =>
                (values.as_ptr() as usize, values.len(), values.capacity()),
            _ => candle_core::bail!("standard tensor storage does not match CPU dtype"),
        };
        let backing_length_bytes = mul(length, width)?;
        let backing_capacity_bytes = mul(capacity, width)?;
        if backing_length_bytes < tensor_payload_bytes || capacity < length {
            candle_core::bail!("standard cache backing storage is smaller than its live view");
        }
        let backing_counted_once = capacity != 0 && self.counted.insert(pointer);
        self.total.live_vectors = add(self.total.live_vectors, live_vectors)?;
        self.total.live_numeric_bytes = add(self.total.live_numeric_bytes, live_numeric_bytes)?;
        self.total.tensor_payload_bytes = add(self.total.tensor_payload_bytes, tensor_payload_bytes)?;
        if backing_counted_once {
            self.total.unique_backing_length_bytes = add(self.total.unique_backing_length_bytes, backing_length_bytes)?;
            self.total.unique_backing_capacity_bytes = add(self.total.unique_backing_capacity_bytes, backing_capacity_bytes)?;
            self.total.backing_allocations = add(self.total.backing_allocations, 1)?;
        }
        self.total.tensors.push(StandardAttentionTensorStorage {
            layer, kind, dtype: Some(dtype), shape: Some([batch, heads, tokens, dimension]),
            current_sequence_len: sequence, live_vectors, live_numeric_bytes, tensor_payload_bytes,
            backing_length_bytes, backing_capacity_bytes, backing_counted_once,
        });
        Ok(())
    }
}

fn add(left: usize, right: usize) -> Result<usize> {
    left.checked_add(right).ok_or_else(|| candle_core::Error::msg("standard cache byte sum overflow"))
}
fn mul(left: usize, right: usize) -> Result<usize> {
    left.checked_mul(right).ok_or_else(|| candle_core::Error::msg("standard cache byte product overflow"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use candle_core::Device;

    #[test]
    fn absent_observer_is_not_an_empty_cache_proof() {
        assert!(StandardCacheObserver::default().snapshot().is_err());
    }

    #[test]
    fn live_f32_views_keep_actual_backing_capacity_and_deduplicate_aliases() -> Result<()> {
        let backing = Tensor::zeros((1, 2, 16, 4), DType::F32, &Device::Cpu)?;
        let first = backing.narrow(2, 0, 3)?;
        let alias = first.narrow(1, 0, 2)?;
        let mut rows = StorageAccumulator::default();
        rows.record(0, "key", 3, None, Some(&first))?;
        rows.record(1, "key", 3, None, Some(&alias))?;
        assert_eq!(rows.total.live_vectors, 12);
        assert_eq!(rows.total.live_numeric_bytes, 192);
        assert_eq!(rows.total.tensor_payload_bytes, 192);
        assert_eq!(rows.total.unique_backing_length_bytes, 512);
        assert!(rows.total.unique_backing_capacity_bytes >= 512);
        assert_eq!(rows.total.backing_allocations, 1);
        assert!(rows.total.tensors[0].backing_counted_once);
        assert!(!rows.total.tensors[1].backing_counted_once);
        assert_eq!(rows.total.tensors[0].dtype, Some("f32"));
        Ok(())
    }

    #[test]
    fn actual_f16_width_is_measured_without_activation_dtype_assumptions() -> Result<()> {
        let tensor = Tensor::zeros((1, 2, 3, 4), DType::F16, &Device::Cpu)?;
        let mut rows = StorageAccumulator::default();
        rows.record(0, "value", 3, None, Some(&tensor))?;
        assert_eq!(rows.total.live_numeric_bytes, 48);
        assert_eq!(rows.total.unique_backing_length_bytes, 48);
        assert_eq!(rows.total.tensors[0].dtype, Some("f16"));
        Ok(())
    }

    #[test]
    fn missing_after_reset_has_zero_bytes_and_unknown_dtype() -> Result<()> {
        let mut rows = StorageAccumulator::default();
        rows.record(0, "key", 0, None, None)?;
        assert_eq!(rows.total.live_vectors, 0);
        assert_eq!(rows.total.unique_backing_capacity_bytes, 0);
        assert_eq!(rows.total.tensors[0].dtype, None);
        assert!(rows.record(0, "key", 1, None, None).is_err());
        Ok(())
    }

    #[test]
    fn unsupported_geometry_dtype_and_overflow_are_rejected() -> Result<()> {
        let mut rows = StorageAccumulator::default();
        for tensor in [Tensor::zeros((2, 2, 3, 4), DType::F32, &Device::Cpu)?,
                       Tensor::zeros((1, 2, 3, 4), DType::F64, &Device::Cpu)?] {
            assert!(rows.record(0, "key", 3, None, Some(&tensor)).is_err());
        }
        let tensor = Tensor::zeros((1, 2, 3, 4), DType::F32, &Device::Cpu)?;
        assert!(rows.record(0, "key", 2, None, Some(&tensor)).is_err());
        assert!(add(usize::MAX, 1).is_err());
        assert!(mul(usize::MAX, 2).is_err());
        Ok(())
    }

    #[test]
    fn rotating_window_layers_account_the_retained_view_only() -> Result<()> {
        // LFM3-VL attention layers retain a 256-token sliding window; the observed
        // tensor is the narrowed window view while the sequence count keeps growing.
        let backing = Tensor::zeros((1, 4, 256, 8), DType::F16, &Device::Cpu)?;
        let windowed = backing.narrow(2, 0, 256)?;
        let mut rows = StorageAccumulator::default();
        rows.record(4, "key", 613, Some(256), Some(&windowed))?;
        assert_eq!(rows.total.live_vectors, 4 * 256);
        assert_eq!(rows.total.tensors[0].current_sequence_len, 613);
        // A view exceeding the retained window is a representation change and is rejected.
        let over = Tensor::zeros((1, 4, 257, 8), DType::F16, &Device::Cpu)?;
        assert!(rows.record(4, "key", 613, Some(256), Some(&over)).is_err());
        Ok(())
    }
}
