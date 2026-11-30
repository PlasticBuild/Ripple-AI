mod ffi;
pub mod policy;
#[cfg(all(target_os = "android", feature = "android-jni"))]
mod android;

use ffi::*;
use policy::{Error, Result};
use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

const PLUGIN: &[u8] = b"llama_cpp\0";
const HTP: &[u8] = b"HTP0\0";
const LIBRARIES: &[&str] = &[
    "libgeniex.so", "libggml-base.so", "libggml-cpu.so",
    "libggml-opencl.so", "libggml-hexagon.so", "libggml.so", "libllama.so",
    "libllama-common.so", "libmtmd.so", "libgeniex_plugin_llama_cpp.so",
];
static INSTANCE: OnceLock<Result<Runtime>> = OnceLock::new();
static SESSION_SEQUENCE: AtomicU64 = AtomicU64::new(1);

struct Api {
    _handles: Vec<usize>, free: Free, create: Create, reset: Reset,
    destroy: Destroy, template: Template, generate: Generate,
    description: [String; 4],
}

#[cfg(unix)]
mod dynamic {
    use super::*;
    #[link(name = "dl")]
    extern "C" {
        fn dlopen(path: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, name: *const c_char) -> *mut c_void;
    }
    pub unsafe fn open(path: &CString) -> Result<usize> {
        let h = dlopen(path.as_ptr(), 2 | 0x100); // RTLD_NOW | RTLD_GLOBAL (Android/Linux).
        if h.is_null() { Err(Error::Pack) } else { Ok(h as usize) }
    }
    pub unsafe fn symbol<T: Copy>(h: usize, name: &[u8]) -> Result<T> {
        let p = dlsym(h as *mut c_void, name.as_ptr().cast());
        if p.is_null() || std::mem::size_of::<T>() != std::mem::size_of::<usize>() {
            return Err(Error::Version);
        }
        Ok(std::mem::transmute_copy(&p))
    }
}

unsafe extern "C" fn quiet_log(_: c_int, _: *const c_char) {}
fn code(n: i32) -> Result<()> { if n == 0 { Ok(()) } else { Err(Error::Native(n)) } }
unsafe fn text(p: *const c_char) -> Result<String> {
    if p.is_null() { return Err(Error::Input); }
    CStr::from_ptr(p).to_str().map(str::to_owned).map_err(|_| Error::Input)
}
fn ctext(s: &str) -> Result<CString> { CString::new(s).map_err(|_| Error::Input) }

impl Api {
    #[cfg(not(unix))]
    fn open(_: &Path) -> Result<Self> { Err(Error::Unsupported) }

    #[cfg(unix)]
    fn open(pack: &Path) -> Result<Self> {
        if !pack.is_absolute() || pack.canonicalize().map_err(|_| Error::Pack)? != pack {
            return Err(Error::Pack);
        }
        for entry in pack.read_dir().map_err(|_| Error::Pack)? {
            let file = entry.map_err(|_| Error::Pack)?.path();
            if !file.is_file() || file.extension().and_then(|s| s.to_str()) != Some("so") ||
                file.canonicalize().map_err(|_| Error::Pack)? != file { return Err(Error::Pack); }
        }
        for name in LIBRARIES {
            let file = pack.join(name);
            if !file.is_file() || file.canonicalize().map_err(|_| Error::Pack)? != file {
                return Err(Error::Pack);
            }
        }
        // Only the fresh, exclusive inference worker may initialize this runtime.
        for key in ["GENIEX_PLUGIN_PATH", "ADSP_LIBRARY_PATH"] {
            if let Some(old) = std::env::var_os(key) {
                if old != pack.as_os_str() { return Err(Error::Pack); }
            }
            std::env::set_var(key, pack);
        }
        unsafe {
            let core = dynamic::open(&ctext(pack.join(LIBRARIES[0]).to_str().ok_or(Error::Pack)?)?)?;
            let set_log: SetLog = dynamic::symbol(core, b"geniex_set_log\0")?;
            code(set_log(Some(quiet_log)))?;
            let mut handles = vec![core];
            for name in &LIBRARIES[1..] {
                handles.push(dynamic::open(&ctext(pack.join(name).to_str().ok_or(Error::Pack)?)?)?);
            }
            let init: Init = dynamic::symbol(core, b"geniex_init\0")?;
            code(init())?;
            let plugin_version: PluginVersion = dynamic::symbol(core, b"geniex_get_plugin_version\0")?;
            if plugin_version(PLUGIN.as_ptr().cast()).is_null() {
                let register: Register = dynamic::symbol(core, b"geniex_register_plugin\0")?;
                let plugin = *handles.last().ok_or(Error::Pack)?;
                code(register(dynamic::symbol(plugin, b"plugin_id\0")?,
                    dynamic::symbol(plugin, b"create_plugin\0")?))?;
            }
            let version: Version = dynamic::symbol(core, b"geniex_version\0")?;
            let sdk = text(version())?;
            if sdk != "0.8.0" && sdk != "v0.8.0" { return Err(Error::Version); }
            let plugin = text(plugin_version(PLUGIN.as_ptr().cast()))?;
            if plugin.is_empty() || plugin.len() > 128 { return Err(Error::Version); }
            let free: Free = dynamic::symbol(core, b"geniex_free\0")?;
            let resolve: Resolve = dynamic::symbol(core, b"geniex_resolve_device\0")?;
            let mut resolved = ResolveOutput::default();
            let resolve_result = resolve(&ResolveInput {
                plugin_id: PLUGIN.as_ptr().cast(), mode: b"npu\0".as_ptr().cast(),
                ngl_default: -1, ..Default::default()
            }, &mut resolved);
            let name = text(resolved.device_id);
            let has_warning = !resolved.warning.is_null();
            if !resolved.device_id.is_null() { free(resolved.device_id.cast()); }
            if !resolved.warning.is_null() { free(resolved.warning.cast()); }
            code(resolve_result)?;
            let devices: Devices = dynamic::symbol(core, b"geniex_get_device_list\0")?;
            let mut listed = DeviceOutput::default();
            let result = devices(&DeviceInput { plugin_id: PLUGIN.as_ptr().cast() }, &mut listed);
            let mut ids = Vec::new();
            let mut description = String::new();
            let readable = listed.count >= 0 && listed.count <= 64 &&
                (listed.count == 0 || (!listed.ids.is_null() && !listed.names.is_null()));
            let list_result = if readable {
                (|| -> Result<()> {
                    for i in 0..listed.count as usize {
                        let id = text(*listed.ids.add(i))?;
                        if id == "HTP0" { description = text(*listed.names.add(i))?; }
                        ids.push(id);
                    }
                    Ok(())
                })()
            } else { Err(Error::Device) };
            // The arrays are owned; each element is a backend-owned string.
            if !listed.ids.is_null() { free(listed.ids.cast()); }
            if !listed.names.is_null() { free(listed.names.cast()); }
            code(result)?;
            list_result?;
            policy::strict_device(&ids, &name?, resolved.ngl, has_warning)?;
            if description.is_empty() || description.len() > 256 { return Err(Error::Device); }
            Ok(Self {
                _handles: handles, free,
                create: dynamic::symbol(core, b"geniex_llm_create\0")?,
                reset: dynamic::symbol(core, b"geniex_llm_reset\0")?,
                destroy: dynamic::symbol(core, b"geniex_llm_destroy\0")?,
                template: dynamic::symbol(core, b"geniex_llm_apply_chat_template\0")?,
                generate: dynamic::symbol(core, b"geniex_llm_generate\0")?,
                description: [sdk, plugin, "HTP0".into(), description],
            })
        }
    }
}

struct Engine { session: u64, handle: usize, context: usize, poisoned: bool }
struct Active { session: u64, request: u64, cancel: Arc<AtomicBool> }
pub struct Runtime {
    api: Api, pack: PathBuf, engine: Mutex<Option<Engine>>,
    active: Mutex<Option<Active>>, poisoned: AtomicBool,
}
struct Operation<'a> { runtime: &'a Runtime, request: u64, cancel: Arc<AtomicBool> }
impl Drop for Operation<'_> {
    fn drop(&mut self) {
        if let Ok(mut active) = self.runtime.active.lock() {
            if active.as_ref().is_some_and(|a| a.request == self.request) { *active = None; }
        }
    }
}
impl Operation<'_> {
    fn current(&self) -> Result<()> {
        if self.cancel.load(Ordering::Acquire) { Err(Error::Cancelled) } else { Ok(()) }
    }
}

#[derive(Clone, Copy)]
pub struct LoadConfig {
    pub context: i32, pub threads: i32, pub batch_threads: i32,
    pub batch: i32, pub micro_batch: i32,
}
#[derive(Clone, Copy)]
pub struct Sampling {
    pub max_tokens: i32, pub temperature: f32, pub top_p: f32,
    pub top_k: i32, pub min_p: f32, pub repetition_penalty: f32, pub seed: i32,
}
pub struct Generated {
    pub text: String, pub prompt_tokens: i64, pub output_tokens: i64,
    pub ttft_us: i64, pub media_us: i64, pub prompt_us: i64,
    pub decode_us: i64, pub stop_reason: String,
}

impl Runtime {
    pub fn initialize(pack: &Path) -> Result<&'static Self> {
        let runtime = INSTANCE.get_or_init(|| Api::open(pack).map(|api| Self {
            api, pack: pack.to_owned(), engine: Mutex::new(None),
            active: Mutex::new(None), poisoned: AtomicBool::new(false),
        })).as_ref().map_err(|e| *e)?;
        if runtime.pack != pack { return Err(Error::Pack); }
        Ok(runtime)
    }
    pub fn existing() -> Result<&'static Self> {
        INSTANCE.get().ok_or(Error::Stale)?.as_ref().map_err(|e| *e)
    }
    pub fn description(&self) -> &[String; 4] { &self.api.description }
    fn begin(&self, session: u64, request: u64) -> Result<Operation<'_>> {
        if self.poisoned.load(Ordering::Acquire) { return Err(Error::Poisoned); }
        if request == 0 || request > i64::MAX as u64 { return Err(Error::Input); }
        let mut active = self.active.lock().map_err(|_| Error::Poisoned)?;
        if active.is_some() { return Err(Error::Busy); }
        let cancel = Arc::new(AtomicBool::new(false));
        *active = Some(Active { session, request, cancel: cancel.clone() });
        Ok(Operation { runtime: self, request, cancel })
    }
    pub fn cancel(&self, session: u64, request: u64) -> bool {
        if let Ok(active) = self.active.lock() {
            if let Some(a) = active.as_ref() {
                if a.session == session && a.request == request {
                    a.cancel.store(true, Ordering::Release);
                    return true;
                }
            }
        }
        false
    }
    pub fn load(&self, request: u64, model: &Path, config: LoadConfig) -> Result<u64> {
        let operation = self.begin(0, request)?;
        let mut engine = self.engine.try_lock().map_err(|_| Error::Busy)?;
        if engine.is_some() { return Err(Error::Busy); }
        if !(256..=2048).contains(&config.context) || !(1..=8).contains(&config.threads) ||
            !(1..=8).contains(&config.batch_threads) || !(1..=512).contains(&config.batch) ||
            !(1..=config.batch).contains(&config.micro_batch) { return Err(Error::Input); }
        if !model.is_absolute() || !model.is_file() || model.canonicalize().map_err(|_| Error::Input)? != model ||
            model.file_name().and_then(|s| s.to_str()) != Some("Qwen3.5-0.8B-Q4_0.gguf") ||
            model.metadata().map_err(|_| Error::Input)?.len() != 507_154_688 {
            return Err(Error::Input);
        }
        let path = ctext(model.to_str().ok_or(Error::Input)?)?;
        let mut handle = std::ptr::null_mut();
        operation.current()?;
        let rc = unsafe { (self.api.create)(&CreateInput {
            model_path: path.as_ptr(), plugin_id: PLUGIN.as_ptr().cast(), device_id: HTP.as_ptr().cast(),
            config: ModelConfig {
                n_ctx: config.context, n_threads: config.threads, n_threads_batch: config.batch_threads,
                n_batch: config.batch, n_ubatch: config.micro_batch, n_seq_max: 1,
                n_gpu_layers: -1, spec_type: b"none\0".as_ptr().cast(), power_mode: 7,
                ..Default::default()
            }, ..Default::default()
        }, &mut handle) };
        if rc != 0 || handle.is_null() {
            if !handle.is_null() && unsafe { (self.api.destroy)(handle) } != 0 {
                self.poisoned.store(true, Ordering::Release);
            }
            return Err(Error::Native(if rc == 0 { -100201 } else { rc }));
        }
        let session = match SESSION_SEQUENCE.fetch_update(Ordering::AcqRel, Ordering::Acquire,
            |n| (n < i64::MAX as u64).then_some(n + 1)) {
            Ok(session) => session,
            Err(_) => {
                unsafe { (self.api.destroy)(handle); }
                self.poisoned.store(true, Ordering::Release);
                return Err(Error::Poisoned);
            }
        };
        *engine = Some(Engine { session, handle: handle as usize,
            context: config.context as usize, poisoned: false });
        if operation.current().is_err() {
            let rc = unsafe { (self.api.destroy)(handle) };
            if rc == 0 { *engine = None; } else { engine.as_mut().unwrap().poisoned = true; }
            return Err(Error::Cancelled);
        }
        Ok(session)
    }
    pub fn close(&self, session: u64) -> Result<()> {
        let active = self.active.lock().map_err(|_| Error::Poisoned)?;
        if active.is_some() { return Err(Error::Busy); }
        let mut engine = self.engine.try_lock().map_err(|_| Error::Busy)?;
        let value = engine.as_mut().ok_or(Error::Stale)?;
        if value.session != session { return Err(Error::Stale); }
        let rc = unsafe { (self.api.destroy)(value.handle as *mut Handle) };
        if rc != 0 { value.poisoned = true; return Err(Error::Native(rc)); }
        *engine = None;
        Ok(())
    }
    pub fn generate(&self, session: u64, request: u64, messages: &[(String, String)],
        thinking: bool, sampling: Sampling, callback: &mut dyn FnMut(&str) -> bool) -> Result<Generated> {
        let operation = self.begin(session, request)?;
        let mut engine = self.engine.try_lock().map_err(|_| Error::Busy)?;
        let value = engine.as_mut().ok_or(Error::Stale)?;
        if value.session != session { return Err(Error::Stale); }
        if value.poisoned { return Err(Error::Poisoned); }
        validate_sampling(sampling)?;
        if messages.is_empty() || messages.len() > 64 || messages.last().map(|m| m.0.as_str()) != Some("user") {
            return Err(Error::Input);
        }
        let mut roles = Vec::new(); let mut contents = Vec::new();
        for (role, content) in messages {
            if !matches!(role.as_str(), "user" | "assistant" | "system") || content.len() > 65536 {
                return Err(Error::Input);
            }
            roles.push(ctext(role)?); contents.push(ctext(content)?);
        }
        let mut c_messages: Vec<ChatMessage> = roles.iter().zip(&contents).map(|(r, c)| ChatMessage {
            role: r.as_ptr(), content: c.as_ptr(), ..Default::default()
        }).collect();
        let h = value.handle as *mut Handle;
        operation.current()?;
        code(unsafe { (self.api.reset)(h) }).inspect_err(|_| value.poisoned = true)?;
        let result = (|| -> Result<Generated> {
            let mut formatted = TemplateOutput::default();
            let rc = unsafe { (self.api.template)(h, &TemplateInput {
                messages: c_messages.as_mut_ptr(), message_count: c_messages.len() as i32,
                thinking, add_generation_prompt: true, ..Default::default()
            }, &mut formatted) };
            let prompt = unsafe { text(formatted.text) };
            if !formatted.text.is_null() { unsafe { (self.api.free)(formatted.text.cast()); } }
            code(rc)?;
            let prompt = prompt?;
            if prompt.is_empty() || !policy::prompt_fits(prompt.len(), sampling.max_tokens as usize, value.context) {
                return Err(Error::Context);
            }
            let prompt = ctext(&prompt)?;
            operation.current()?;
            let mut sampler = Sampler { temperature: sampling.temperature, top_p: sampling.top_p,
                top_k: sampling.top_k, min_p: sampling.min_p, repetition_penalty: sampling.repetition_penalty,
                seed: sampling.seed, ..Default::default() };
            let config = GenerateConfig { max_tokens: sampling.max_tokens, sampler: &mut sampler,
                ..Default::default() };
            let mut callback_context = CallbackContext { callback, cancel: &operation.cancel, pending: Vec::new() };
            let mut output = GenerateOutput::default();
            let rc = unsafe { (self.api.generate)(h, &GenerateInput {
                prompt: prompt.as_ptr(), config: &config, on_token: Some(on_token),
                user_data: (&mut callback_context as *mut CallbackContext<'_>).cast(),
                ..Default::default()
            }, &mut output) };
            let full = unsafe { text(output.text) };
            let reason = unsafe { text(output.profile.stop_reason) };
            if !output.text.is_null() { unsafe { (self.api.free)(output.text.cast()); } }
            operation.current()?;
            code(rc)?;
            let p = output.profile;
            let reason = reason?;
            if !policy::valid_stop(&reason) || p.prompt_tokens < 1 || p.generated_tokens < 0 ||
                p.generated_tokens > sampling.max_tokens as i64 ||
                [p.ttft, p.media_time, p.prompt_time, p.decode_time].iter().any(|n| *n < 0) ||
                p.media_time != 0 || p.draft_n_total != 0 || p.draft_n_accepted != 0 {
                return Err(Error::Input);
            }
            Ok(Generated { text: full?, prompt_tokens: p.prompt_tokens, output_tokens: p.generated_tokens,
                ttft_us: p.ttft, media_us: p.media_time, prompt_us: p.prompt_time,
                decode_us: p.decode_time, stop_reason: reason })
        })();
        // Even rejected/failed turns may have populated model state.
        let reset = unsafe { (self.api.reset)(h) };
        if reset != 0 {
            value.poisoned = true;
            operation.current()?;
            return Err(Error::Native(reset));
        }
        operation.current()?;
        result
    }
}

fn validate_sampling(s: Sampling) -> Result<()> {
    if !(1..=512).contains(&s.max_tokens) || !s.temperature.is_finite() ||
        !(0.0..=2.0).contains(&s.temperature) || s.temperature == 0.0 || !s.top_p.is_finite() ||
        !(0.0..=1.0).contains(&s.top_p) || s.top_p == 0.0 || !(1..=1000).contains(&s.top_k) ||
        !s.min_p.is_finite() || !(0.0..=1.0).contains(&s.min_p) || s.min_p == 0.0 || s.seed == 0 ||
        !s.repetition_penalty.is_finite() || !(0.01..=10.0).contains(&s.repetition_penalty) {
        return Err(Error::Input);
    }
    Ok(())
}
struct CallbackContext<'a> {
    callback: &'a mut dyn FnMut(&str) -> bool, cancel: &'a AtomicBool, pending: Vec<u8>,
}
unsafe extern "C" fn on_token(token: *const c_char, data: *mut c_void) -> bool {
    let context = &mut *data.cast::<CallbackContext<'_>>();
    if context.cancel.load(Ordering::Acquire) { return false; }
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if token.is_null() { return false; }
        context.pending.extend_from_slice(CStr::from_ptr(token).to_bytes());
        if context.pending.len() > 65536 { return false; }
        let prefix = match std::str::from_utf8(&context.pending) {
            Ok(_) => context.pending.len(),
            Err(e) if e.error_len().is_none() => e.valid_up_to(),
            Err(_) => return false,
        };
        if prefix == 0 { return true; }
        let emitted = (context.callback)(std::str::from_utf8(&context.pending[..prefix]).unwrap());
        context.pending.drain(..prefix);
        emitted
    })).unwrap_or(false);
    if !result { context.cancel.store(true, Ordering::Release); }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    static TEST_SERIAL: Mutex<()> = Mutex::new(());
    static RESETS: AtomicU64 = AtomicU64::new(0);
    static DESTROYS: AtomicU64 = AtomicU64::new(0);
    unsafe extern "C" fn free(p: *mut c_void) { drop(CString::from_raw(p.cast())); }
    unsafe extern "C" fn create(_: *const CreateInput, _: *mut *mut Handle) -> i32 { -100013 }
    unsafe extern "C" fn reset(_: *mut Handle) -> i32 { RESETS.fetch_add(1, Ordering::AcqRel); 0 }
    unsafe extern "C" fn destroy(_: *mut Handle) -> i32 { DESTROYS.fetch_add(1, Ordering::AcqRel); 0 }
    unsafe extern "C" fn template(_: *mut Handle, _: *const TemplateInput, out: *mut TemplateOutput) -> i32 {
        (*out).text = CString::new("synthetic public prompt").unwrap().into_raw(); 0
    }
    unsafe extern "C" fn generate(_: *mut Handle, input: *const GenerateInput, out: *mut GenerateOutput) -> i32 {
        let input = &*input;
        let continued = (input.on_token.unwrap())(b"a\0".as_ptr().cast(), input.user_data);
        (*out).text = CString::new("a").unwrap().into_raw();
        (*out).profile = Profile { prompt_tokens: 4, generated_tokens: 1,
            stop_reason: if continued { b"eos\0".as_ptr().cast() } else { b"user\0".as_ptr().cast() },
            ..Default::default() };
        0
    }
    fn runtime() -> Runtime {
        Runtime { api: Api { _handles: vec![], free, create, reset, destroy, template, generate,
            description: ["0.8.0".into(), "test".into(), "HTP0".into(), "test".into()] },
            pack: PathBuf::from("/test"), engine: Mutex::new(Some(Engine {
                session: 7, handle: 1, context: 2048, poisoned: false })),
            active: Mutex::new(None), poisoned: AtomicBool::new(false) }
    }
    fn sampling() -> Sampling {
        Sampling { max_tokens: 32, temperature: 0.7, top_p: 0.8,
            top_k: 20, min_p: 0.05, repetition_penalty: 1.0, seed: 42 }
    }
    fn messages() -> Vec<(String, String)> { vec![("user".into(), "public".into())] }
    #[test]
    fn arm64_abi_layout_matches_pinned_c_assertions() {
        if std::mem::size_of::<usize>() != 8 { return; }
        use std::mem::{offset_of, size_of};
        assert_eq!(size_of::<ModelConfig>(), 80);
        assert_eq!(offset_of!(ModelConfig, power_mode), 76);
        assert_eq!(size_of::<CreateInput>(), 112);
        assert_eq!(size_of::<ChatMessage>(), 48);
        assert_eq!(size_of::<TemplateInput>(), 32);
        assert_eq!(size_of::<Sampler>(), 48);
        assert_eq!(size_of::<GenerateConfig>(), 72);
        assert_eq!(offset_of!(GenerateConfig, sliding_window), 60);
        assert_eq!(size_of::<GenerateInput>(), 48);
        assert_eq!(size_of::<Profile>(), 88);
        assert_eq!(size_of::<GenerateOutput>(), 96);
    }
    #[test]
    fn cancellation_is_correlated_and_destroy_waits_for_return() {
        let _serial = TEST_SERIAL.lock().unwrap();
        RESETS.store(0, Ordering::Release); DESTROYS.store(0, Ordering::Release);
        let r = runtime();
        let result = r.generate(7, 91, &messages(), false, sampling(), &mut |_| {
            assert!(!r.cancel(7, 90)); assert!(!r.cancel(8, 91));
            assert_eq!(r.close(7), Err(Error::Busy));
            assert_eq!(DESTROYS.load(Ordering::Acquire), 0);
            assert!(r.cancel(7, 91)); true
        });
        assert!(matches!(result, Err(Error::Cancelled)));
        assert!(r.active.lock().unwrap().is_none());
        assert_eq!(RESETS.load(Ordering::Acquire), 2);
        assert_eq!(r.close(7), Ok(()));
        assert_eq!(DESTROYS.load(Ordering::Acquire), 1);
    }
    #[test]
    fn each_turn_resets_before_and_after_without_cross_chat_kv() {
        let _serial = TEST_SERIAL.lock().unwrap(); RESETS.store(0, Ordering::Release);
        let r = runtime();
        for request in [1, 2] {
            let output = r.generate(7, request, &messages(), false, sampling(), &mut |_| true).unwrap();
            assert_eq!(output.text, "a"); assert_eq!(output.prompt_tokens, 4);
        }
        assert_eq!(RESETS.load(Ordering::Acquire), 4);
    }
    #[test]
    fn callback_refusal_cannot_become_late_success() {
        let _serial = TEST_SERIAL.lock().unwrap();
        let r = runtime();
        assert!(matches!(r.generate(7, 1, &messages(), false, sampling(), &mut |_| false), Err(Error::Cancelled)));
        assert!(r.active.lock().unwrap().is_none());
    }
    #[test]
    fn wrong_session_and_tool_payload_fail_before_template_or_generate() {
        let _serial = TEST_SERIAL.lock().unwrap(); RESETS.store(0, Ordering::Release);
        let r = runtime();
        assert!(matches!(r.generate(8, 1, &messages(), false, sampling(), &mut |_| true), Err(Error::Stale)));
        assert!(matches!(r.generate(7, 2, &[("tool".into(), "hidden".into())], false,
            sampling(), &mut |_| true), Err(Error::Input)));
        assert_eq!(RESETS.load(Ordering::Acquire), 0);
    }
    #[test]
    fn failed_reset_poison_prevents_next_generation() {
        let _serial = TEST_SERIAL.lock().unwrap();
        unsafe extern "C" fn bad_reset(_: *mut Handle) -> i32 { -100000 }
        let mut r = runtime(); r.api.reset = bad_reset;
        assert!(matches!(r.generate(7, 1, &messages(), false, sampling(), &mut |_| true), Err(Error::Native(-100000))));
        assert!(matches!(r.generate(7, 2, &messages(), false, sampling(), &mut |_| true), Err(Error::Poisoned)));
    }
    #[test]
    fn vendor_zero_as_default_parameters_are_refused_instead_of_silently_changed() {
        let s = sampling();
        for value in [Sampling { temperature: 0.0, ..s }, Sampling { top_p: 0.0, ..s },
            Sampling { min_p: 0.0, ..s }, Sampling { seed: 0, ..s },
            Sampling { temperature: f32::NAN, ..s }] {
            assert_eq!(validate_sampling(value), Err(Error::Input));
        }
        assert_eq!(validate_sampling(s), Ok(()));
    }
    #[test]
    fn split_utf8_tokens_emit_valid_text_without_lossy_replacement() {
        let cancel = AtomicBool::new(false); let mut rendered = String::new();
        let mut callback = |s: &str| { rendered.push_str(s); true };
        let mut context = CallbackContext { callback: &mut callback, cancel: &cancel, pending: Vec::new() };
        unsafe {
            assert!(on_token(b"\xc3\0".as_ptr().cast(), (&mut context as *mut CallbackContext<'_>).cast()));
            assert!(on_token(b"\xa9\0".as_ptr().cast(), (&mut context as *mut CallbackContext<'_>).cast()));
        }
        assert!(context.pending.is_empty());
        drop(context); assert_eq!(rendered, "\u{e9}");
    }
}
