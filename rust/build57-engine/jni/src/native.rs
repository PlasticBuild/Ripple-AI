use crate::wire;
use crate::native_contract::retained_failure;
use jni::{JNIEnv, objects::{JByteArray, JObject, JObjectArray, JValue}, sys::{jbyteArray, jint, jlong}};
use ripple_inference::{CancelHandle, EngineFailure, FailureKind, RequestContext, TextChannel};
use ripple_inference::mistral::{EngineOptions, RustEngine};
use std::{ptr, sync::{LazyLock, Mutex, atomic::{AtomicU64, Ordering}}, time::{Duration, Instant}};

struct NativeState {
    runtime: tokio::runtime::Runtime,
    engine: Option<RustEngine>,
    spec: Option<wire::ModelLoad>,
    unjoined_runtime: bool,
}
static ENGINE: LazyLock<Mutex<Option<NativeState>>> = LazyLock::new(|| Mutex::new(None));
static ACTIVE: LazyLock<Mutex<Option<(u64, CancelHandle)>>> = LazyLock::new(|| Mutex::new(None));
static CANCELLED_THROUGH: AtomicU64 = AtomicU64::new(0);

/// Semantic wire ABI: version 2 adds explicit backend/cache load selection.
#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_RustInferenceNative_abiVersion(
    _env:JNIEnv<'_>, _this:JObject<'_>,
) -> jint { 2 }

struct Lease(u64);
impl Drop for Lease {
    fn drop(&mut self) {
        if let Ok(mut active) = ACTIVE.lock() {
            if active.as_ref().is_some_and(|(id,_)| *id == self.0) { *active = None; }
        }
    }
}

fn begin(request: jlong, timeout: jlong, releasing: bool) -> Result<(RequestContext, Lease), &'static str> {
    if request <= 0 || !(1..=900_000).contains(&timeout) { return Err("request_context_invalid"); }
    let id = request as u64;
    let mut active = ACTIVE.lock().map_err(|_| "worker_state_invalid")?;
    if active.is_some() { return Err("worker_busy"); }
    if !releasing && id <= CANCELLED_THROUGH.load(Ordering::Acquire) { return Err("request_cancelled"); }
    let cancel = CancelHandle::default();
    *active = Some((id,cancel.clone()));
    Ok((RequestContext { request_id:id, cancellation:cancel, deadline:Instant::now()+Duration::from_millis(timeout as u64) },Lease(id)))
}

fn read(env: &JNIEnv<'_>, bytes: &JByteArray<'_>, limit: usize) -> Result<Vec<u8>, &'static str> {
    let n=env.get_array_length(bytes).map_err(|_| "jni_input_invalid")?;
    if n<0 || n as usize>limit { return Err("jni_input_limit"); }
    env.convert_byte_array(bytes).map_err(|_| "jni_input_invalid")
}

fn failure(error: EngineFailure) -> &'static str {
    // SDK error strings can include private paths/token text. Never log/forward them.
    match error.kind {
        FailureKind::Validation=>"request_invalid", FailureKind::Load=>"model_load_failed",
        FailureKind::Inference=>"inference_failed", FailureKind::Cancelled=>"request_cancelled",
        FailureKind::Deadline=>"request_deadline", FailureKind::Sink=>"stream_closed",
        FailureKind::Retirement=>"worker_retirement_required",
    }
}

fn output<'local>(env: &mut JNIEnv<'local>, action: impl FnOnce(&mut JNIEnv<'local>)->Result<Vec<u8>, &'static str>) -> jbyteArray {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| action(env)));
    match result {
        Ok(Ok(bytes)) => match env.byte_array_from_slice(&bytes) {
            Ok(array)=>array.into_raw(), Err(_)=>ptr::null_mut(),
        },
        failed => {
            let code=match failed { Ok(Err(code))=>code, _=>"worker_state_invalid" };
            if !env.exception_check().unwrap_or(true) { let _=env.throw_new("java/lang/IllegalStateException",code); }
            ptr::null_mut()
        }
    }
}

fn state<'a>(guard: &'a mut Option<NativeState>) -> Result<&'a mut NativeState, &'static str> {
    if guard.is_none() {
        let runtime=tokio::runtime::Builder::new_multi_thread().worker_threads(2).max_blocking_threads(4)
            .enable_all().build().map_err(|_| "worker_runtime_unavailable")?;
        *guard=Some(NativeState { runtime,engine:None,spec:None,unjoined_runtime:false });
    }
    let state=guard.as_mut().unwrap();
    if state.unjoined_runtime { return Err("worker_retirement_required"); }
    Ok(state)
}

fn same_spec(a: &wire::ModelLoad, b: &wire::ModelLoad) -> bool {
    a.spec.profile==b.spec.profile && a.spec.model==b.spec.model && a.spec.projector==b.spec.projector &&
        a.spec.original_assets==b.spec.original_assets && a.backend==b.backend && a.cache==b.cache
}

/// No model, prompt, image, inference or environment-dependent backend substitution.
#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_RustInferenceNative_probeVulkan<'local>(
    mut env: JNIEnv<'local>, _this: JObject<'local>, request: jlong, timeout: jlong,
) -> jbyteArray {
    output(&mut env, |_| {
        if !(1..=4_000).contains(&timeout) { return Err("capability_deadline_invalid"); }
        let (context, _lease) = begin(request, timeout, false)?;
        let guard = ENGINE.lock().map_err(|_| "worker_state_invalid")?;
        let has_model = guard.as_ref().is_some_and(|state| state.engine.is_some() || state.spec.is_some());
        let unjoined = guard.as_ref().is_some_and(|state| state.unjoined_runtime);
        #[cfg(feature="vulkan")]
        let open = || match ripple_vulkan::VulkanDevice::open(768 * 1024 * 1024, false) {
            Ok(device) => Ok(crate::vulkan_capability_contract::Opened::Device(device)),
            Err(ripple_vulkan::ComputeError::Unavailable(_)) => Ok(crate::vulkan_capability_contract::Opened::Unavailable),
            Err(_) => Err("vulkan_capability_failed"),
        };
        #[cfg(not(feature="vulkan"))]
        let open = || Ok(crate::vulkan_capability_contract::Opened::<()>::NotCompiled);
        let value = crate::vulkan_capability_contract::probe(has_model, unjoined,
            || context.check().map_err(failure), open)?;
        serde_json::to_vec(&serde_json::json!({"schema":1,"status":value.wire(),
            "runtimeRetired":true,"modelLoaded":false,"generationDispatched":false}))
            .map_err(|_| "jni_output_invalid")
    })
}

fn options(load:&wire::ModelLoad,context:&RequestContext)->Result<EngineOptions,EngineFailure> {
    context.check()?;
    let mut options=EngineOptions::default();
    #[cfg(feature="vulkan")]
    if load.backend!=wire::Backend::Cpu {
        // A fixed, bounded admission budget. Unsupported layers stay explicitly
        // on CPU at load; a submitted GPU request is never replayed on CPU.
        match ripple_vulkan::VulkanDevice::open(768*1024*1024,false) {
            Ok(device)=>options.vulkan=Some(std::sync::Arc::new(device)),
            Err(ripple_vulkan::ComputeError::Unavailable(_)) if load.backend==wire::Backend::Automatic=>{},
            Err(_)=>return Err(EngineFailure::idle(FailureKind::Load,"Vulkan compute unavailable")),
        }
    }
    #[cfg(not(feature="vulkan"))]
    if load.backend==wire::Backend::Vulkan {
        return Err(EngineFailure::idle(FailureKind::Load,"Vulkan engine not compiled"));
    }
    context.check()?;
    Ok(options)
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_RustInferenceNative_load<'local>(
    mut env: JNIEnv<'local>, _this: JObject<'local>, request:jlong, metadata:JByteArray<'local>, timeout:jlong,
) -> jbyteArray {
    output(&mut env,|env| {
        let spec=wire::load(&read(env,&metadata,wire::LOAD_JSON_BYTES)?)?;
        let (context,_lease)=begin(request,timeout,false)?;
        let mut guard=ENGINE.lock().map_err(|_| "worker_state_invalid")?;
        let current=state(&mut guard)?;
        context.check().map_err(failure)?;
        if !(current.engine.as_ref().is_some_and(RustEngine::is_loaded) && current.spec.as_ref().is_some_and(|s| same_spec(s,&spec))) {
            if let Some(engine)=current.engine.take() {
                current.spec=None;
                if let Err(error)=current.runtime.block_on(engine.release()) {
                    current.unjoined_runtime=true;return Err(failure(error));
                }
            }
            let selected=options(&spec,&context).map_err(failure)?;
            let loaded=current.runtime.block_on(RustEngine::load_with_options(spec.spec.clone(),&context,selected));
            match loaded {
                Ok(engine)=> {
                    #[cfg(feature="vulkan")]
                    let gpu_layers=engine.vulkan_layer_counts().map_or(0, |(gpu,_)|gpu);
                    #[cfg(not(feature="vulkan"))]
                    let gpu_layers=0;
                    if let Err(code)=wire::validate_loaded_backend(spec.backend,gpu_layers) {
                        if let Err(error)=current.runtime.block_on(engine.release()) {
                            current.unjoined_runtime=true; return Err(failure(error));
                        }
                        return Err(code);
                    }
                    current.engine=Some(engine);current.spec=Some(spec);
                },
                Err(error)=> { current.unjoined_runtime=!error.runtime_retired;return Err(failure(error)); },
            }
        }
        context.check().map_err(failure)?;
        let engine=current.engine.as_ref().ok_or("model_not_loaded")?;
        #[cfg(feature="vulkan")]
        let counts=engine.vulkan_layer_counts();
        #[cfg(not(feature="vulkan"))]
        let counts:Option<(usize,usize)>=None;
        serde_json::to_vec(&serde_json::json!({"loaded":true,"runtimeRetired":true,"needsReload":false,
            "backend":if counts.is_some_and(|(gpu,_)|gpu>0){"rust_vulkan"}else{"rust_cpu"},
            "vulkanLayers":counts.map(|(gpu,_)|gpu).unwrap_or(0),
            "cpuLayers":counts.map(|(_,cpu)|cpu),
        })).map_err(|_|"jni_output_invalid")
    })
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_RustInferenceNative_generate<'local>(
    mut env: JNIEnv<'local>, _this:JObject<'local>, request:jlong, metadata:JByteArray<'local>,
    rgb:JObjectArray<'local>, timeout:jlong, callback:JObject<'local>,
) -> jbyteArray {
    output(&mut env,|env| {
        let metadata=read(env,&metadata,wire::REQUEST_JSON_BYTES)?;
        let count=env.get_array_length(&rgb).map_err(|_| "jni_input_invalid")?;
        if !(0..=4).contains(&count) || callback.is_null() { return Err("jni_input_invalid"); }
        let mut images=Vec::with_capacity(count as usize);
        for i in 0..count {
            let image=env.get_object_array_element(&rgb,i).map_err(|_| "jni_input_invalid")?;
            let image=JByteArray::from(image);
            images.push(read(env,&image,768*768*3)?);
        }
        let input=wire::generate(&metadata,images)?;
        let (context,_lease)=begin(request,timeout,false)?;
        let mut guard=ENGINE.lock().map_err(|_| "worker_state_invalid")?;
        let current=state(&mut guard)?;
        let spec=current.spec.as_ref().ok_or("model_not_loaded")?;
        wire::validate_generation_mode(&input,spec)?;
        let engine=current.engine.as_mut().ok_or("model_not_loaded")?;
        let mut sink=|event:ripple_inference::StreamEvent| {
            context.check()?;
            let channel:jint=if event.channel==TextChannel::Answer {0} else {1};
            let mut rest=event.text.as_str();
            while !rest.is_empty() {
                let mut end=rest.len().min(8192);
                while !rest.is_char_boundary(end) {end-=1;}
                let part=&rest[..end];rest=&rest[end..];
                let bytes=env.byte_array_from_slice(part.as_bytes()).map_err(|_| EngineFailure::new(FailureKind::Sink))?;
                let bytes=JObject::from(bytes);
                let result=env.call_method(&callback,"onToken","(JI[B)Z",&[
                    JValue::Long(event.request_id as jlong),JValue::Int(channel),JValue::Object(&bytes),
                ]).and_then(|v|v.z());
                let _=env.delete_local_ref(bytes);
                if !matches!(result,Ok(true)) { context.cancellation.cancel(); return Err(EngineFailure::new(FailureKind::Sink)); }
                context.check()?;
            }
            Ok(())
        };
        let result=current.runtime.block_on(engine.generate(input,&context,&mut sink));
        match result {
            Ok(generation)=> {
                if !generation.runtime_retired { current.unjoined_runtime=true; }
                serde_json::to_vec(&serde_json::json!({
                    "text":generation.text,"thinking":generation.thinking,"finishReason":generation.finish_reason,
                    "promptTokens":generation.prompt_tokens,"outputTokens":generation.output_tokens,
                    "runtimeRetired":generation.runtime_retired,"needsReload":generation.needs_reload,
                })).map_err(|_| "jni_output_invalid")
            },
            Err(error)=> {
                current.unjoined_runtime=!error.runtime_retired;
                if !env.exception_check().unwrap_or(true) {
                    if let Some(bytes) = retained_failure(&error, engine.is_loaded()) { return Ok(bytes); }
                }
                Err(failure(error))
            },
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_RustInferenceNative_cancel(
    _env:JNIEnv<'_>, _this:JObject<'_>, request:jlong,
) {
    if request<=0 { return; }
    let id=request as u64;
    // Covers cancellation before native registration and the load/generate gap.
    CANCELLED_THROUGH.fetch_max(id,Ordering::AcqRel);
    if let Ok(active)=ACTIVE.lock() {
        if let Some((active_id,handle))=&*active { if *active_id<=id {handle.cancel();} }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_RustInferenceNative_release<'local>(
    mut env:JNIEnv<'local>, _this:JObject<'local>, request:jlong, timeout:jlong,
) -> jbyteArray {
    output(&mut env,|_| {
        let (_context,_lease)=begin(request,timeout,true)?;
        let mut guard=ENGINE.lock().map_err(|_| "worker_state_invalid")?;
        if let Some(current)=guard.as_mut() {
            if current.unjoined_runtime { return Err("worker_retirement_required"); }
            if let Some(engine)=current.engine.take() {
                if let Err(error)=current.runtime.block_on(engine.release()) {
                    current.unjoined_runtime=true;return Err(failure(error));
                }
            }
            current.spec=None;
        }
        Ok(br#"{"runtimeRetired":true,"needsReload":true}"#.to_vec())
    })
}
