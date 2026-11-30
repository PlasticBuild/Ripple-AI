use std::sync::{Arc, Mutex, OnceLock};

use mistralrs::{
    CustomLogitsProcessor, Device, GgufModelBuilder, Model, ModelDType,
    Constraint, NormalRequest, Request, RequestMessage, Response, SamplingParams, Tensor, TypedPromptSegment,
    TokenSource, CacheTransform,

};

use crate::*;
use crate::numeric_tokens::{numeric_token, penalty_history};

#[path = "cache_observers.rs"]
mod cache_observers;

pub use crate::cache_metrics::StandardAttentionStorage;

/// Standard-cache storage observed before and after the same ordered reset.
/// Actual tensor dtype and backing storage are reported separately from RSS.
#[derive(Clone, Debug)]
pub struct StandardRequestStorage {
    pub request_id: u64,
    pub before_reset: StandardAttentionStorage,
    pub after_reset: StandardAttentionStorage,
}

/// Modes are selected before loading; a running request never changes backend
/// or cache representation. Default remains the Rust CPU reference cache.
#[derive(Default)]
pub struct EngineOptions {
    #[cfg(feature = "vulkan")]
    pub vulkan: Option<Arc<ripple_vulkan::VulkanDevice>>,
}

pub struct RustEngine {
    model: Option<Model>,
    profile: ModelProfile,
    text_template: Option<Arc<mistralrs::core::ChatTemplate>>,
    numeric_tokens: Arc<Vec<u32>>,
    unjoined: bool,
    execution: Arc<crate::execution::RequestExecutionSlot>,
    standard: Option<Arc<crate::cache_metrics::StandardCacheObserver>>,
    last_standard_storage: Option<StandardRequestStorage>,
    #[cfg(feature = "vulkan")]
    vulkan: Option<VulkanState>,
}

#[cfg(feature = "vulkan")]
struct VulkanState {
    layers: Arc<crate::vulkan::VulkanLayers>,
}

pub fn initialize_worker() -> Result<(), EngineFailure> {
    static THREADS: OnceLock<Result<(), String>> = OnceLock::new();
    THREADS.get_or_init(|| {
        // The dedicated inference worker never contacts a model repository.
        std::env::set_var("HF_HUB_OFFLINE", "1");
        rayon::ThreadPoolBuilder::new().num_threads(4).build_global()
            .map_err(|error| error.to_string())
    }).clone()
        .map_err(|error| EngineFailure::described(FailureKind::Load, error))
}

impl RustEngine {
    pub async fn load(spec: LoadSpec, context: &RequestContext) -> Result<Self, EngineFailure> {
        Self::load_with_options(spec, context, EngineOptions::default()).await
    }

    /// Explicit Vulkan selection. Unsupported prepared tensor formats remain on
    /// the Rust CPU path; a submitted GPU operation never silently falls back.
    #[cfg(feature = "vulkan")]
    pub async fn load_with_vulkan(
        spec: LoadSpec,
        context: &RequestContext,
        device: Arc<ripple_vulkan::VulkanDevice>,
    ) -> Result<Self, EngineFailure> {
        Self::load_with_options(spec, context,
            EngineOptions { vulkan: Some(device), ..EngineOptions::default() }).await
    }

    pub async fn load_with_options(
        spec: LoadSpec,
        context: &RequestContext,
        options: EngineOptions,
    ) -> Result<Self, EngineFailure> {
        context.check().map_err(|mut error| { error.runtime_retired = true; error })?;
        let local = crate::assets::admit(&spec)?;
        #[cfg(feature = "vulkan")]
        if !spec.profile.supports_vulkan() && options.vulkan.is_some() {
            return Err(EngineFailure::validation("Vulkan is not admitted for this text profile"));
        }
        if !spec.profile.supports_images() {
            // Read only the GGUF metadata/index, not tensor payloads. Never assign
            // Qwen control framing to an unrelated architecture.
            let mut file = std::fs::File::open(&local.model)
                .map_err(|e| EngineFailure::idle(FailureKind::Load, e.to_string()))?;
            let content = candle_core::quantized::gguf_file::Content::read(&mut file)
                .map_err(|e| EngineFailure::idle(FailureKind::Load, e.to_string()))?;
            if !matches!(content.metadata.get("general.architecture"),
                Some(candle_core::quantized::gguf_file::Value::String(architecture)) if architecture == spec.profile.architecture()) {
                return Err(EngineFailure::validation("text-only model does not match the selected architecture"));
            }
            context.check().map_err(|mut error| { error.runtime_retired = true; error })?;
        }
        initialize_worker()?;
        let hf_cache = local.hf_cache_directory();
        let model = local.model;
        let projector = local.projector;
        let assets = local.directory;
        let model_dir = model.parent().unwrap();
        let execution = Arc::new(crate::execution::RequestExecutionSlot::default());
        let text_template = spec.profile.uses_text_template().then(|| Arc::new(TextTemplateObserver::default()));
        let numeric_tokens = Arc::new(NumericTokenObserver::default());
        let standard = spec.profile.supports_images().then(|| Arc::new(crate::cache_metrics::StandardCacheObserver::default()));
        #[cfg(feature = "vulkan")]
        let vulkan = options.vulkan.map(|device| VulkanState {
            layers: Arc::new(crate::vulkan::VulkanLayers::new(device, execution.clone())) });
        let load_lease = execution.install(context)?;
        let builder = GgufModelBuilder::new(model_dir.to_string_lossy(), vec![
            model.file_name().unwrap().to_string_lossy().into_owned(),
        ]);
        let builder = if spec.profile.supports_images() {
            builder.with_mmproj_files(vec![projector.file_name().unwrap().to_string_lossy().into_owned()])
                .with_tok_model_id(assets.to_string_lossy())
        } else { builder }; // Embedded tokenizer/config; no vision loader or repository access.
        let builder = if spec.profile == ModelProfile::MiniCpm3 {
            builder.with_normal_loader_type(mistralrs::NormalLoaderType::MiniCpm3)
                .with_tok_model_id(assets.to_string_lossy())
        } else { builder }; // Mandatory pinned original config; tokenizer remains embedded.
        let builder = if spec.profile == ModelProfile::Rocket {
            builder.with_normal_loader_type(mistralrs::NormalLoaderType::StableLm)
                .with_tokenizer_json(assets.join("tokenizer.json").to_string_lossy())
        } else { builder };
        let builder = if matches!(spec.profile, ModelProfile::Mistral03 | ModelProfile::Mistral03Q4 | ModelProfile::OpenHermes | ModelProfile::SiliconMaid) {
            builder.with_normal_loader_type(mistralrs::NormalLoaderType::Mistral)
        } else { builder };
        let builder = builder.from_hf_cache_path(hf_cache)
        .with_token_source(TokenSource::None)
        .with_force_cpu()
        .with_device(Device::Cpu)
        .with_dtype(ModelDType::F32)
        .with_max_num_seqs(1)
        .with_prefix_cache_n(mistralrs::PrefixCacheCapacity::DISABLED)
        .with_max_model_len(spec.profile.context_tokens())
        .with_max_edge(MAX_IMAGE_EDGE);
        #[cfg(feature = "vulkan")]
        let builder = if let Some(backend) = vulkan.as_ref() {
            builder.with_layer_transform(backend.layers.clone())
        } else { builder };
        let mut cache_observers: Vec<Arc<dyn CacheTransform>> = Vec::new();
        if let Some(observer) = standard.as_ref() {
            cache_observers.push(observer.clone());
        }
        if let Some(observer) = text_template.as_ref() {
            cache_observers.push(observer.clone());
        }
        cache_observers.push(numeric_tokens.clone());
        let builder = builder.with_cache_transform(Arc::new(
            cache_observers::CompositeCacheObserver::new(cache_observers)));
        let loaded = builder.build().await
        .map_err(|e| EngineFailure::described(FailureKind::Load, e.to_string()))?;
        // Keep the load request installed through warmup and an ordered idle
        // acknowledgement, including kernels/cache work scheduled by the loader.
        if let Err(error) = loaded.reset_request_state().await {
            let mut failure = EngineFailure::described(FailureKind::Load, error);
            failure.runtime_retired = loaded.shutdown().await.is_ok();
            #[cfg(feature = "vulkan")]
            if vulkan.as_ref().is_some_and(|backend| backend.layers.is_retired()) {
                failure.runtime_retired = false;
            }
            if failure.runtime_retired {
                failure.runtime_retired = load_lease.retire().is_ok();
            }
            return Err(failure);
        }
        #[cfg(feature = "vulkan")]
        if vulkan.as_ref().is_some_and(|backend| backend.layers.is_retired()) {
            let _ = loaded.shutdown().await;
            return Err(EngineFailure::described(FailureKind::Retirement,
                "Vulkan retirement requires the owned worker process to terminate"));
        }
        if let Err(mut error) = context.check() {
            error.runtime_retired = loaded.shutdown().await.is_ok();
            #[cfg(feature = "vulkan")]
            if vulkan.as_ref().is_some_and(|backend| backend.layers.is_retired()) {
                error.runtime_retired = false;
            }
            if error.runtime_retired { error.runtime_retired = load_lease.retire().is_ok(); }
            return Err(error);
        }
        if let Err(error) = load_lease.retire() {
            let _ = loaded.shutdown().await;
            return Err(error);
        }
        let text_template = text_template.and_then(|observer| observer.0.lock().ok().and_then(|template| template.clone()));
        let numeric_tokens = numeric_tokens.0.lock().ok().map(|ids| ids.clone()).unwrap_or_default();
        Ok(Self { model: Some(loaded), profile: spec.profile, text_template, numeric_tokens, unjoined: false, execution,
            standard, last_standard_storage: None,
            #[cfg(feature = "vulkan")] vulkan })
    }

    pub fn profile(&self) -> ModelProfile { self.profile }
    pub fn last_standard_storage(&self) -> Option<&StandardRequestStorage> {
        self.last_standard_storage.as_ref()
    }
    pub fn is_loaded(&self) -> bool {
        self.model.is_some() && !self.unjoined && !self.backend_retired()
    }

    fn backend_retired(&self) -> bool {
        #[cfg(feature = "vulkan")]
        { self.vulkan.as_ref().is_some_and(|backend| backend.layers.is_retired()) }
        #[cfg(not(feature = "vulkan"))]
        { false }
    }

    #[cfg(feature = "vulkan")]
    pub fn vulkan_layer_counts(&self) -> Option<(usize, usize)> {
        self.vulkan.as_ref().map(|backend| backend.layers.layer_counts())
    }

    /// Successfully completed GPU products and matrix batch rows, excluding
    /// prepared weights and CPU embedding lookup. Read at joined boundaries.
    #[cfg(feature = "vulkan")]
    pub fn vulkan_completed_work(&self) -> Option<(u64, u64)> {
        self.vulkan.as_ref().map(|backend| backend.layers.completed_work())
    }

    pub async fn generate(
        &mut self,
        request: GenerateRequest,
        context: &RequestContext,
        sink: &mut dyn FnMut(StreamEvent) -> Result<(), EngineFailure>,
    ) -> Result<Generation, EngineFailure> {
        self.last_standard_storage = None;
        if self.unjoined { return Err(EngineFailure::described(FailureKind::Retirement, "previous engine retirement unconfirmed")); }
        if self.backend_retired() {
            self.unjoined = true;
            return Err(EngineFailure::described(FailureKind::Retirement,
                "Vulkan retirement requires the owned worker process to terminate"));
        }
        request.validate_for_profile(self.profile)?;
        #[cfg(feature = "vulkan")]
        if request.output_mode == OutputMode::TaskRoute && self.vulkan.is_some() {
            return Err(EngineFailure::validation("task routing requires CPU"));
        }
        context.check().map_err(|mut error| { error.runtime_retired = true; error.needs_reload = false; error })?;
        if self.model.is_none() {
            let mut error = EngineFailure::idle(FailureKind::Load, "engine needs loading");
            error.needs_reload = true;
            return Err(error);
        }
        let execution_lease = match self.execution.install(context) {
            Ok(lease) => lease,
            Err(error) => {
                self.unjoined = true;
                return Err(EngineFailure::described(FailureKind::Retirement, error.to_string()));
            }
        };
        // If this future is dropped at any await, the missing handle cannot
        // subsequently masquerade as a joined, empty engine.
        self.unjoined = true;
        let model = self.model.take().expect("model availability checked");
        let mut result = generate_inner(&model, self.profile, self.text_template.as_deref(), self.numeric_tokens.clone(), request, context, sink).await;
        let before_standard = if result.is_ok() {
            self.standard.as_ref().map(|cache| cache.snapshot()).transpose()
        } else { Ok(None) };
        let reset = model.reset_request_state().await;
        let after_standard = if reset.is_ok() && matches!(&before_standard, Ok(Some(_))) {
            self.standard.as_ref().map(|cache| cache.snapshot()).transpose()
        } else { Ok(None) };
        match (before_standard, after_standard) {
            (Ok(Some(before_reset)), Ok(Some(after_reset))) => {
                self.last_standard_storage = Some(StandardRequestStorage {
                    request_id: context.request_id, before_reset, after_reset,
                });
            }
            (Err(error), _) | (_, Err(error)) => {
                result = Err(EngineFailure::described(FailureKind::Inference,
                    format!("Standard-cache storage accounting failed: {error}")));
            }
            _ => {}
        }
        if reset.is_ok() && !self.backend_retired() {
            self.model = Some(model);
            execution_lease.retire()?;
            self.unjoined = false;
            // A caller can cancel while the scheduler is acknowledging reset.
            // Joined cleanup does not turn that late cancellation into success.
            if let Err(mut error) = context.check() {
                error.runtime_retired = true;
                error.needs_reload = false;
                return Err(error);
            }
            return result.map(|mut generation| {
                generation.runtime_retired = true;
                generation.needs_reload = false;
                generation
            }).map_err(|mut error| {
                error.runtime_retired = true;
                error.needs_reload = false;
                error
            });
        }
        let backend_retired = self.backend_retired();
        let joined = model.shutdown().await.is_ok();
        if backend_retired || self.backend_retired() {
            // Joining the model scheduler does not acknowledge completion of a
            // submitted Vulkan operation. Keep the lease occupied and the
            // worker tainted until its own process has actually terminated.
            self.unjoined = true;
            return Err(EngineFailure::described(FailureKind::Retirement,
                "Vulkan retirement requires the owned worker process to terminate"));
        }
        let mut retired = joined;
        if retired { retired = execution_lease.retire().is_ok(); }
        self.unjoined = !retired;
        if retired {
            if let Err(mut error) = context.check() {
                error.runtime_retired = true;
                error.needs_reload = true;
                return Err(error);
            }
        }
        match result {
            Ok(mut generation) if retired => {
                generation.runtime_retired = true;
                generation.needs_reload = true;
                Ok(generation)
            }
            Err(mut error) => {
                error.runtime_retired = retired;
                error.needs_reload = true;
                Err(error)
            }
            Ok(_) => Err(EngineFailure::described(FailureKind::Retirement, "joined engine retirement failed")),
        }
    }

    pub async fn release(mut self) -> Result<(), EngineFailure> {
        if self.unjoined || self.backend_retired() {
            return Err(EngineFailure::described(FailureKind::Retirement, "previous engine retirement unconfirmed"));
        }
        if let Some(model) = self.model.take() {
            model.shutdown().await.map_err(|e| EngineFailure::described(FailureKind::Retirement, e))?;
        }
        if self.backend_retired() {
            return Err(EngineFailure::described(FailureKind::Retirement,
                "Vulkan retirement requires the owned worker process to terminate"));
        }
        Ok(())
    }
}


#[derive(Default)]
struct TextTemplateObserver(Mutex<Option<Arc<mistralrs::core::ChatTemplate>>>);
impl CacheTransform for TextTemplateObserver {
    fn prepare(&self, pipeline: &mut dyn mistralrs::core::Pipeline) -> candle_core::Result<()> {
        let template = pipeline.get_chat_template().ok_or_else(|| candle_core::Error::msg("text model template unavailable"))?;
        *self.0.lock().map_err(|_| candle_core::Error::msg("text template observer poisoned"))? = Some(template);
        Ok(())
    }
}

#[derive(Default)]
struct NumericTokenObserver(Mutex<Arc<Vec<u32>>>);
impl CacheTransform for NumericTokenObserver {
    fn prepare(&self, pipeline: &mut dyn mistralrs::core::Pipeline) -> candle_core::Result<()> {
        let mut ids = pipeline.tokenizer().map(|tokenizer| tokenizer.get_vocab(true).into_iter()
            .filter_map(|(token, id)| numeric_token(&token).then_some(id)).collect::<Vec<_>>()).unwrap_or_default();
        ids.sort_unstable();
        ids.dedup();
        *self.0.lock().map_err(|_| candle_core::Error::msg("numeric token observer poisoned"))? = Arc::new(ids);
        Ok(())
    }
}

struct OutputPenalties {
    sampler: Sampler,
    initial_context_len: Mutex<Option<usize>>,
    numeric_tokens: Arc<Vec<u32>>,
}

impl CustomLogitsProcessor for OutputPenalties {
    fn apply(&self, logits: &Tensor, context: &[u32]) -> mistralrs::Result<Tensor> {
        let mut initial = self.initial_context_len.lock().map_err(|_| {
            candle_core::Error::msg("penalty state poisoned")
        })?;
        let prompt_len = *initial.get_or_insert(context.len());
        if context.len() < prompt_len {
            return Err(candle_core::Error::msg("penalty context moved backwards"));
        }
        let mut values = logits.to_vec1::<f32>()?;
        let history = penalty_history(&context[prompt_len..], &self.numeric_tokens);
        self.sampler.filter(&mut values, &history)
            .map_err(candle_core::Error::msg)?;
        Tensor::from_vec(values, logits.shape(), logits.device())
    }
}

fn output_constraint(mode: OutputMode) -> Constraint {
    match mode { OutputMode::None => Constraint::None, OutputMode::TaskRoute => Constraint::Regex(TASK_ROUTE_REGEX.into()) }
}

async fn generate_inner(
    model: &Model,
    profile: ModelProfile,
    text_template: Option<&mistralrs::core::ChatTemplate>,
    numeric_tokens: Arc<Vec<u32>>,
    request: GenerateRequest,
    context: &RequestContext,
    sink: &mut dyn FnMut(StreamEvent) -> Result<(), EngineFailure>,
) -> Result<Generation, EngineFailure> {
    let prompt = if profile.uses_text_template() { crate::text_templates::frame(profile, text_template, &request)? } else { crate::framing::frame(profile, &request).into_iter().map(|part| match part {
        crate::framing::FramePart::Control(text) => TypedPromptSegment::TrustedControl(text),
        crate::framing::FramePart::Text(text) => TypedPromptSegment::Text(text),
    }).collect() };
    let mut images = Vec::new();
    for message in request.messages {
        let prepared = message.images.into_iter().map(|image| {
            image::RgbImage::from_raw(image.width, image.height, image.rgb)
                .map(image::DynamicImage::ImageRgb8)
                .ok_or_else(|| EngineFailure::validation("invalid RGB image buffer"))
        }).collect::<Result<Vec<_>, _>>()?;
        images.extend(prepared);
    }
    let (tx, mut rx) = tokio::sync::mpsc::channel(1);
    let mut sampling = SamplingParams::neutral();
    // Upstream request admission interprets None as temperature 1, not greedy.
    sampling.temperature = Some(request.sampler.temperature as f64);
    sampling.top_k = Some(usize::MAX);
    sampling.top_p = Some(1.0);
    sampling.min_p = Some(0.0);
    sampling.repetition_penalty = Some(1.0);
    sampling.frequency_penalty = Some(0.0);
    sampling.presence_penalty = Some(0.0);
    sampling.max_len = Some(request.max_output_tokens);
    let request_id = usize::try_from(context.request_id).map_err(|_| EngineFailure::validation("request ID overflow"))?;
    let mut normal = NormalRequest::new_simple(RequestMessage::TypedMultimodalChat {
        prompt,
        images,
        preserve_initial_whitespace: profile == ModelProfile::Llama2Base,
    }, sampling, tx, request_id, None, None);
    normal.constraint = output_constraint(request.output_mode);
    normal.seed = request.sampler.seed;
    normal.is_streaming = true;
    normal.truncate_sequence = false;
    normal.logits_processors = Some(vec![Arc::new(OutputPenalties {
        sampler: request.sampler, initial_context_len: Mutex::new(None), numeric_tokens,
    })]);
    context.check()?;
    model.inner().send_request_async(Request::Normal(Box::new(normal))).await
        .map_err(|e| EngineFailure::described(FailureKind::Inference, e.to_string()))?;
    let mut generation = Generation {
        text: String::new(), thinking: String::new(), finish_reason: String::new(),
        prompt_tokens: 0, output_tokens: 0, runtime_retired: false, needs_reload: true,
    };
    loop {
        let response = tokio::select! {
            biased;
            _ = context.cancellation.cancelled() => return Err(EngineFailure::new(FailureKind::Cancelled)),
            _ = tokio::time::sleep_until(context.deadline.into()) => return Err(EngineFailure::new(FailureKind::Deadline)),
            response = rx.recv() => response,
        };
        context.check()?;
        let response = response.ok_or_else(|| EngineFailure::described(FailureKind::Inference, "stream ended without terminal response"))?;
        match response {
            Response::Chunk(chunk) => {
                if let Some(usage) = chunk.usage {
                    generation.prompt_tokens = usage.prompt_tokens;
                    generation.output_tokens = usage.completion_tokens;
                }
                for choice in chunk.choices {
                    if choice.index != 0 { return Err(EngineFailure::described(FailureKind::Inference, "unexpected multiple choices")); }
                    for (channel, value) in [(TextChannel::Thinking, choice.delta.reasoning_content), (TextChannel::Answer, choice.delta.content)] {
                        if let Some(text) = value.filter(|value| !value.is_empty()) {
                            let total = generation.text.len().checked_add(generation.thinking.len())
                                .and_then(|n| n.checked_add(text.len()));
                            if total.is_none_or(|n| n > MAX_RESPONSE_BYTES) {
                                return Err(EngineFailure::described(FailureKind::Inference, "response exceeds byte budget"));
                            }
                            context.check()?;
                            sink(StreamEvent { request_id: context.request_id, channel, text: text.clone() })
                                .map_err(|e| EngineFailure::described(FailureKind::Sink, e.to_string()))?;
                            match channel { TextChannel::Answer => generation.text.push_str(&text), TextChannel::Thinking => generation.thinking.push_str(&text) }
                        }
                    }
                    if let Some(reason) = choice.finish_reason { generation.finish_reason = reason; }
                }
                if !generation.finish_reason.is_empty() { break; }
            }
            Response::InternalError(error) | Response::ValidationError(error) => return Err(EngineFailure::described(FailureKind::Inference, error.to_string())),
            Response::ModelError(error, _) => return Err(EngineFailure::described(FailureKind::Inference, error)),
            _ => return Err(EngineFailure::described(FailureKind::Inference, "unexpected inference response type")),
        }
    }
    rx.close();
    if generation.text.is_empty() && generation.thinking.is_empty() {
        return Err(EngineFailure::described(FailureKind::Inference, "model returned no text"));
    }
    request.output_mode.validate_terminal(&generation.text, &generation.thinking, &generation.finish_reason, generation.output_tokens)?;
    Ok(generation)
}

#[cfg(test)]
mod task_route_tests {
    use super::*;
    #[test]
    fn task_route_uses_the_fixed_native_regex_and_none_has_no_grammar() {
        assert!(matches!(output_constraint(OutputMode::None), Constraint::None));
        match output_constraint(OutputMode::TaskRoute) {
            Constraint::Regex(regex) => assert_eq!(regex, r"(SIMPLE|COMPLEX)\|(NONE|DOCUMENTS|OBJECTS|VOICE|ALL)"),
            _ => panic!("task route must install its native recognizer"),
        }
    }

}
