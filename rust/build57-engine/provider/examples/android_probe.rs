//! Synthetic-only first runtime probe. No private prompt or image input is accepted.
use std::{path::PathBuf, time::{Duration, Instant}};
use ripple_inference::{mistral::{EngineOptions, RustEngine, StandardAttentionStorage}, *};

#[derive(Clone, Copy, PartialEq, Eq)]
enum Backend { Cpu, Vulkan, VulkanSoftwareTest }
impl Backend {
    fn gpu(self) -> bool { self != Self::Cpu }
    fn name(self) -> &'static str {
        match self { Self::Cpu => "rust_cpu", Self::Vulkan => "rust_vulkan", Self::VulkanSoftwareTest => "rust_vulkan_software_test" }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Scenario { Smoke, LongContext }
impl Scenario {
    fn name(self) -> &'static str {
        match self { Self::Smoke => "smoke", Self::LongContext => "long-context" }
    }
}

fn long_reference() -> String {
    let mut text = String::from("The reference access word is CALYPSO. Remember that exact uppercase word.\n");
    for _ in 0..100 {
        text.push_str("The harbor stores clean water, copper wire, spare cloth, smooth stone, and glass jars.\n");
    }
    text.push_str("\nWhat is the reference access word? Reply with only that uppercase word, without punctuation.");
    text
}

fn nullable<T: std::fmt::Display>(value: Option<T>) -> String {
    value.map(|value| value.to_string()).unwrap_or_else(|| "null".into())
}

fn gpu_layers(engine: &RustEngine) -> Option<(usize, usize)> {
    #[cfg(feature = "vulkan")]
    { engine.vulkan_layer_counts() }
    #[cfg(not(feature = "vulkan"))]
    { let _ = engine; None }
}

fn gpu_work(engine: &RustEngine) -> Option<(u64, u64)> {
    #[cfg(feature = "vulkan")]
    { engine.vulkan_completed_work() }
    #[cfg(not(feature = "vulkan"))]
    { let _ = engine; None }
}

fn standard_storage_json(storage: &StandardAttentionStorage) -> String {
    let tensors = storage.tensors.iter().map(|tensor| format!(
        "{{\"layer\":{},\"kind\":{},\"dtype\":{},\"shape\":{},\"currentSequenceLen\":{},\"liveVectors\":{},\"liveNumericBytes\":{},\"tensorPayloadBytes\":{},\"backingLengthBytes\":{},\"backingCapacityBytes\":{},\"backingCountedOnce\":{}}}",
        tensor.layer, quoted(tensor.kind), tensor.dtype.map(quoted).unwrap_or_else(|| "null".into()),
        tensor.shape.map(|shape| format!("{shape:?}")).unwrap_or_else(|| "null".into()),
        tensor.current_sequence_len, tensor.live_vectors, tensor.live_numeric_bytes,
        tensor.tensor_payload_bytes, tensor.backing_length_bytes, tensor.backing_capacity_bytes,
        tensor.backing_counted_once)).collect::<Vec<_>>().join(",");
    format!("{{\"layers\":{},\"liveVectors\":{},\"liveNumericBytes\":{},\"tensorPayloadBytes\":{},\"uniqueBackingLengthBytes\":{},\"uniqueBackingCapacityBytes\":{},\"backingAllocations\":{},\"tensors\":[{}]}}",
        storage.layers, storage.live_vectors, storage.live_numeric_bytes, storage.tensor_payload_bytes,
        storage.unique_backing_length_bytes, storage.unique_backing_capacity_bytes,
        storage.backing_allocations, tensors)
}

fn quoted(text: &str) -> String {
    let mut output = String::from("\"");
    for character in text.chars() {
        match character {
            '"' => output.push_str("\\\""),
            '\\' => output.push_str("\\\\"),
            '\n' => output.push_str("\\n"),
            '\r' => output.push_str("\\r"),
            '\t' => output.push_str("\\t"),
            value if value < ' ' => output.push_str(&format!("\\u{:04x}", value as u32)),
            value => output.push(value),
        }
    }
    output.push('"');
    output
}

fn fixture_colors_match(text: &str) -> bool {
    let mut red = false;
    let mut blue = false;
    for word in text.split(|character: char| !character.is_ascii_alphabetic()) {
        red |= word.eq_ignore_ascii_case("red");
        blue |= word.eq_ignore_ascii_case("blue");
    }
    red && blue
}

fn context(id: u64, seconds: u64) -> RequestContext {
    RequestContext { request_id: id, cancellation: CancelHandle::default(),
        deadline: Instant::now() + Duration::from_secs(seconds) }
}

fn request(image: bool, long_context: bool) -> GenerateRequest {
    let images = if image {
        let mut rgb = Vec::with_capacity(64 * 64 * 3);
        for y in 0..64 {
            for x in 0..64 {
                rgb.extend_from_slice(if (16..48).contains(&x) && (16..48).contains(&y) {
                    &[240, 20, 20]
                } else { &[0, 32, 224] });
            }
        }
        vec![RgbImage { width: 64, height: 64, rgb }]
    } else { Vec::new() };
    GenerateRequest {
        system: "You are a concise assistant.".into(),
        messages: vec![ChatMessage { role: Role::User,
            text: if long_context { long_reference() }
                else if image { "Describe the two main colors in this image in a few words.".into() }
                else { "Reply with exactly the word READY.".into() }, images }],
        max_output_tokens: 16,
        sampler: Sampler { temperature: 0.0, seed: Some(5701), ..Sampler::default() },
        enable_thinking: false,
        output_mode: OutputMode::None,
    }
}

async fn probe(spec: LoadSpec, backend: Backend, scenario: Scenario) -> Result<(), String> {
    let process_started = Instant::now();
    let load_started = Instant::now();
    let load_context = context(1, 180);
    #[allow(unused_mut)]
    let mut options = EngineOptions::default();
    #[cfg(feature = "vulkan")]
    if backend.gpu() {
        let device = std::sync::Arc::new(ripple_vulkan::VulkanDevice::open(
            768 * 1024 * 1024, backend == Backend::VulkanSoftwareTest,
        ).map_err(|error| error.to_string())?);
        let info = device.info();
        if backend == Backend::Vulkan && info.software {
            return Err("hardware Vulkan mode admitted a software adapter".into());
        }
        println!("{{\"event\":\"vulkan_adapter\",\"name\":{},\"driver\":{},\"deviceType\":{},\"software\":{},\"softwareTestAllowed\":{},\"maxStorageBufferBytes\":{},\"admittedBytes\":{}}}",
            quoted(&info.name), quoted(&info.driver), quoted(&info.device_type), info.software,
            backend == Backend::VulkanSoftwareTest, info.max_storage_buffer_bytes, info.admitted_bytes);
        options.vulkan = Some(device);
    }
    #[cfg(not(feature = "vulkan"))]
    if backend.gpu() { return Err("Vulkan backend was not compiled into this probe".into()); }
    let loaded = RustEngine::load_with_options(spec, &load_context, options).await;
    let mut engine = loaded.map_err(|error| error.to_string())?;
    let layers = gpu_layers(&engine);
    if backend.gpu() && !layers.is_some_and(|(gpu, _)| gpu > 0) {
        let _ = engine.release().await;
        return Err("selected Vulkan backend prepared no GPU matrix layers".into());
    }
    println!("{{\"event\":\"loaded\",\"elapsedMs\":{},\"backend\":{},\"cache\":{},\"cacheSeed\":{},\"profile\":{},\"scenario\":{},\"gpuLayerCount\":{},\"cpuRetainedLayerCount\":{}}}",
        load_started.elapsed().as_millis(), quoted(backend.name()), quoted("standard"),
        0, quoted(engine.profile().id()), quoted(scenario.name()),
        nullable(layers.map(|(gpu, _)| gpu)), nullable(layers.map(|(_, cpu)| cpu)));
    let mut results = Vec::new();
    let mut failed = None;
    let cases = if scenario == Scenario::LongContext {
        [(2, "text_before", false), (3, "long_reference", false), (4, "text_after", false)]
    } else { [(2, "text_before", false), (3, "synthetic_rgb", true), (4, "text_after", false)] };
    for (index, name, image) in cases {
        let long_context = scenario == Scenario::LongContext && index == 3;
        let started = Instant::now();
        let mut answer_stream = String::new();
        let mut thinking_stream = String::new();
        let mut events = 0;
        let mut first_answer_at = None;
        let mut last_answer_at = None;
        let mut inter_answer_delta_us = Vec::new();
        let work_before = gpu_work(&engine);
        let mut sink = |event: StreamEvent| {
            if event.request_id != index { return Err(EngineFailure::validation("stream owner mismatch")); }
            events += 1;
            match event.channel {
                TextChannel::Answer => {
                    if !event.text.is_empty() {
                        let now = Instant::now();
                        first_answer_at.get_or_insert(now);
                        if let Some(previous) = last_answer_at {
                            inter_answer_delta_us.push(now.duration_since(previous).as_micros());
                        }
                        last_answer_at = Some(now);
                    }
                    answer_stream.push_str(&event.text);
                }
                TextChannel::Thinking => thinking_stream.push_str(&event.text),
            }
            Ok(())
        };
        match engine.generate(request(image, long_context), &context(index, 90), &mut sink).await {
            Ok(generation) => {
                let stream_exact = generation.text == answer_stream && generation.thinking == thinking_stream;
                let limits = generation.output_tokens > 0 && generation.output_tokens <= 16;
                let fixture_color_match = !image || fixture_colors_match(&generation.text);
                let reference_word_match = !long_context || generation.text.trim() == "CALYPSO";
                let long_token_range_match = !long_context || (1800..=2400).contains(&generation.prompt_tokens);
                let work_after = gpu_work(&engine);
                let gpu_work_valid = !backend.gpu() || work_before.zip(work_after)
                    .is_some_and(|((products_before, rows_before), (products_after, rows_after))|
                        products_after > products_before && rows_after > rows_before);
                let ttft_us = first_answer_at.map(|first| first.duration_since(started).as_micros());
                let decode_span_us = first_answer_at.zip(last_answer_at)
                    .map(|(first, last)| last.duration_since(first).as_micros());
                println!("{{\"event\":\"stream_timing\",\"name\":{},\"timeToFirstAnswerDeltaUs\":{},\"answerDeltaSpanUs\":{},\"interAnswerDeltaUs\":{:?},\"exactTokenTimings\":false,\"gpuCompletedProductsBefore\":{},\"gpuCompletedProductsAfter\":{},\"gpuCompletedBatchRowsBefore\":{},\"gpuCompletedBatchRowsAfter\":{},\"gpuWorkObserved\":{}}}",
                    quoted(name), nullable(ttft_us), nullable(decode_span_us), inter_answer_delta_us,
                    nullable(work_before.map(|(products, _)| products)), nullable(work_after.map(|(products, _)| products)),
                    nullable(work_before.map(|(_, rows)| rows)), nullable(work_after.map(|(_, rows)| rows)),
                    if backend.gpu() { if gpu_work_valid { "true" } else { "false" } } else { "null" });
                let storage_valid = if let Some(storage) = engine.last_standard_storage() {
                    let valid = storage.request_id == index && storage.before_reset.layers > 0
                        && storage.before_reset.live_vectors > 0 && storage.before_reset.live_numeric_bytes > 0
                        && storage.after_reset.live_vectors == 0 && storage.after_reset.live_numeric_bytes == 0
                        && storage.before_reset.layers == storage.after_reset.layers;
                    println!("{{\"event\":\"standard_cache_storage\",\"requestId\":{},\"beforeReset\":{},\"afterReset\":{},\"isProcessRss\":false,\"passed\":{}}}",
                        storage.request_id, standard_storage_json(&storage.before_reset),
                        standard_storage_json(&storage.after_reset), valid);
                    valid
                } else { false };
                let valid = stream_exact && limits && events > 0 && generation.runtime_retired
                    && !generation.needs_reload && engine.is_loaded() && storage_valid && fixture_color_match
                    && gpu_work_valid && reference_word_match && long_token_range_match;
                println!("{{\"event\":\"case\",\"name\":{},\"elapsedMs\":{},\"streamEvents\":{},\"streamExact\":{},\"fixtureColorMatch\":{},\"referenceWordMatch\":{},\"longContextTokenRangeMatch\":{},\"promptTokens\":{},\"outputTokens\":{},\"runtimeRetired\":{},\"needsReload\":{},\"finishReason\":{},\"text\":{},\"thinking\":{},\"passed\":{}}}",
                    quoted(name), started.elapsed().as_millis(), events, stream_exact,
                    if image { if fixture_color_match { "true" } else { "false" } } else { "null" },
                    if long_context { if reference_word_match { "true" } else { "false" } } else { "null" },
                    if long_context { if long_token_range_match { "true" } else { "false" } } else { "null" },
                    generation.prompt_tokens,
                    generation.output_tokens, generation.runtime_retired, generation.needs_reload,
                    quoted(&generation.finish_reason), quoted(&generation.text), quoted(&generation.thinking), valid);
                results.push(generation);
                if !valid { failed = Some(format!("{} runtime/stream/token/fixture-content/GPU-work invariant failed", name)); break; }
            }
            Err(error) => {
                println!("{{\"event\":\"case_error\",\"name\":{},\"elapsedMs\":{},\"kind\":{},\"runtimeRetired\":{},\"needsReload\":{},\"error\":{}}}",
                    quoted(name), started.elapsed().as_millis(), quoted(&format!("{:?}", error.kind)),
                    error.runtime_retired, error.needs_reload, quoted(&error.message));
                failed = Some(error.to_string());
                break;
            }
        }
    }
    let reset_exact = results.len() == 3 && results[0].text == results[2].text
        && results[0].thinking == results[2].thinking
        && results[0].prompt_tokens == results[2].prompt_tokens
        && results[0].output_tokens == results[2].output_tokens;
    let release_started = Instant::now();
    let released = engine.release().await.map_err(|error| error.to_string());
    println!("{{\"event\":\"summary\",\"syntheticOnly\":true,\"scenario\":{},\"fixedSeed\":5701,\"maxOutputTokens\":16,\"resetExact\":{},\"joinedRelease\":{},\"releaseMs\":{},\"wholeProcessWorkMs\":{},\"passed\":{}}}",
        quoted(scenario.name()), reset_exact, released.is_ok(), release_started.elapsed().as_millis(), process_started.elapsed().as_millis(),
        failed.is_none() && reset_exact && released.is_ok());
    released?;
    if let Some(error) = failed { return Err(error); }
    if !reset_exact { return Err("text result changed after middle request/reset".into()); }
    Ok(())
}

fn main() {
    let arguments = std::env::args().skip(1).collect::<Vec<_>>();
    if !(4..=7).contains(&arguments.len()) {
        eprintln!("usage: android_probe <fast|balanced|quality|high_quality|max_quality> <model.gguf> <projector.gguf> <local-config-directory> [dense] [cpu|vulkan|vulkan-software-test] [smoke|long-context]");
        std::process::exit(2);
    }
    let profile = match arguments[0].as_str() {
        "fast" => ModelProfile::Fast, "balanced" => ModelProfile::Balanced,
        "quality" => ModelProfile::Quality, "high_quality" => ModelProfile::HighQuality,
        "max_quality" => ModelProfile::MaxQuality,
        _ => { eprintln!("unknown human profile name"); std::process::exit(2); }
    };
    let spec = LoadSpec { profile, model: PathBuf::from(&arguments[1]),
        projector: PathBuf::from(&arguments[2]), original_assets: PathBuf::from(&arguments[3]) };
    match arguments.get(4).map(String::as_str) {
        None | Some("dense") => {},
        _ => { eprintln!("unsupported cache mode; only dense is available"); std::process::exit(2); }
    };
    let backend = match arguments.get(5).map(String::as_str) {
        None | Some("cpu") => Backend::Cpu,
        Some("vulkan") => Backend::Vulkan,
        Some("vulkan-software-test") => Backend::VulkanSoftwareTest,
        _ => { eprintln!("unknown backend"); std::process::exit(2); }
    };
    let scenario = match arguments.get(6).map(String::as_str) {
        None | Some("smoke") => Scenario::Smoke,
        Some("long-context") => Scenario::LongContext,
        _ => { eprintln!("unknown scenario"); std::process::exit(2); }
    };
    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    if let Err(error) = runtime.block_on(probe(spec, backend, scenario)) {
        eprintln!("synthetic provider probe failed: {}", error);
        std::process::exit(1);
    }
}
