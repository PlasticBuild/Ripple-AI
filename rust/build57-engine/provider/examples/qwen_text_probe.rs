//! Public synthetic text-only Qwen benchmark. Never reads a private question or image.
use ripple_inference::{mistral::RustEngine, *};
use std::{path::PathBuf, time::{Duration, Instant}};

fn context(request_id: u64, seconds: u64) -> RequestContext {
    RequestContext { request_id, cancellation: CancelHandle::default(), deadline: Instant::now() + Duration::from_secs(seconds) }
}
fn request() -> GenerateRequest {
    GenerateRequest { system: "You are a helpful assistant. Answer in one short sentence.".into(),
        messages: vec![ChatMessage { role: Role::User, text: "How do you eat an apple?".into(), images: vec![] }],
        max_output_tokens: 32, sampler: Sampler { seed: Some(5901), ..Sampler::default() }, enable_thinking: false, output_mode: OutputMode::None }
}
async fn probe(model: PathBuf) -> Result<(), String> {
    println!("event=configuration profile=qwen35_text backend=cpu cache=standard context_tokens=4096 configured_rayon_threads=4 configured_tokio_workers=2 max_output_tokens=32 seed=5901 temperature=0.55 top_k=20 top_p=0.9 repeat_penalty=1.08 presence_penalty=0.25 thinking=false");
    println!("synthetic_question=How do you eat an apple?");
    let directory = model.parent().ok_or("model directory required")?.to_owned();
    let spec = LoadSpec { profile: ModelProfile::Qwen35Text, model, projector: PathBuf::new(), original_assets: directory };
    let started = Instant::now();
    let mut engine = RustEngine::load(spec, &context(1, 120)).await.map_err(|e| e.to_string())?;
    println!("event=loaded profile=qwen35_text backend=cpu cache=standard elapsed_ms={}", started.elapsed().as_millis());
    let mut failed = None;
    for id in 2..=4 {
        let start = Instant::now(); let mut first = None; let mut stream = String::new();
        let mut sink = |event: StreamEvent| {
            if event.request_id != id { return Err(EngineFailure::validation("stream owner mismatch")); }
            if event.channel == TextChannel::Answer { if !event.text.is_empty() { first.get_or_insert(start.elapsed()); } stream.push_str(&event.text); }
            Ok(())
        };
        match engine.generate(request(), &context(id, 120), &mut sink).await {
            Ok(result) => {
                let valid = result.runtime_retired && !result.needs_reload && engine.is_loaded()
                    && result.text == stream && !result.text.trim().is_empty() && (1..=32).contains(&result.output_tokens);
                println!("event=case id={} request_ordinal={} preceding_successful_generations={} elapsed_ms={} first_answer_delta_ms={:?} prompt_tokens={} output_tokens={} stream_exact={} joined={} reusable={} passed={}",
                    id, id - 1, id - 2, start.elapsed().as_millis(), first.map(|v| v.as_millis()), result.prompt_tokens, result.output_tokens,
                    result.text == stream, result.runtime_retired, engine.is_loaded(), valid);
                println!("synthetic_answer={:?}", result.text);
                if !valid { failed = Some("synthetic text/stream/retirement invariant failed".to_string()); break; }
            }
            Err(error) => { failed = Some(error.to_string()); break; }
        }
    }
    let release = engine.release().await.map_err(|e| e.to_string());
    println!("event=release joined={} passed={}", release.is_ok(), failed.is_none() && release.is_ok());
    release?; if let Some(error) = failed { return Err(error); } Ok(())
}
fn main() {
    let args = std::env::args().skip(1).collect::<Vec<_>>();
    if args.len() != 1 { eprintln!("usage: qwen_text_probe <absolute Qwen_Qwen3.5-4B-Q5_K_M.gguf>"); std::process::exit(2); }
    let model = PathBuf::from(&args[0]); if !model.is_absolute() { std::process::exit(2); }
    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    if let Err(error) = runtime.block_on(probe(model)) { eprintln!("synthetic text probe failed: {error}"); std::process::exit(1); }
}
