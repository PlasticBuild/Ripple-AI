// Copyright (c) 2024-2026 Qualcomm Technologies, Inc. and/or its subsidiaries.
// SPDX-License-Identifier: BSD-3-Clause
// ABI transcription of Qualcomm GenieX v0.8.0/sdk/include/geniex.h.
// Validate against the pinned header with tests/abi_layout.c before Android use.
use std::ffi::{c_char, c_int, c_void};

pub type Handle = c_void;
pub type LogCallback = unsafe extern "C" fn(c_int, *const c_char);
pub type TokenCallback = unsafe extern "C" fn(*const c_char, *mut c_void) -> bool;
pub type PluginId = unsafe extern "C" fn() -> *const c_char;
pub type CreatePlugin = unsafe extern "C" fn() -> *mut c_void;

#[repr(C)]
pub struct DeviceInput { pub plugin_id: *const c_char }
#[repr(C)]
pub struct DeviceOutput {
    pub ids: *mut *const c_char,
    pub names: *mut *const c_char,
    pub count: i32,
}
#[repr(C)]
pub struct ResolveInput {
    pub plugin_id: *const c_char, pub model_name: *const c_char,
    pub mode: *const c_char, pub ngl_default: i32,
}
#[repr(C)]
pub struct ResolveOutput {
    pub device_id: *mut c_char, pub ngl: i32, pub warning: *mut c_char,
}
#[repr(C)]
pub struct ModelConfig {
    pub n_ctx: i32, pub n_threads: i32, pub n_threads_batch: i32,
    pub n_batch: i32, pub n_ubatch: i32, pub n_seq_max: i32,
    pub n_gpu_layers: i32,
    pub chat_template_path: *const c_char,
    pub chat_template_content: *const c_char,
    pub spec_type: *const c_char, pub spec_draft_model: *const c_char,
    pub spec_n_max: i32, pub spec_n_min: i32, pub spec_p_min: f32,
    pub power_mode: c_int,
}
#[repr(C)]
pub struct CreateInput {
    pub model_path: *const c_char, pub tokenizer_path: *const c_char,
    pub config: ModelConfig, pub plugin_id: *const c_char,
    pub device_id: *const c_char,
}
#[repr(C)]
pub struct ChatMessage {
    pub role: *const c_char, pub content: *const c_char,
    pub tool_calls: *mut c_void, pub tool_call_count: i32,
    pub tool_call_id: *const c_char, pub tool_name: *const c_char,
}
#[repr(C)]
pub struct TemplateInput {
    pub messages: *mut ChatMessage, pub message_count: i32,
    pub tools: *const c_char, pub thinking: bool,
    pub add_generation_prompt: bool,
}
#[repr(C)]
pub struct TemplateOutput { pub text: *mut c_char }
#[repr(C)]
pub struct Sampler {
    pub temperature: f32, pub top_p: f32, pub top_k: i32,
    pub min_p: f32, pub repetition_penalty: f32,
    pub presence_penalty: f32, pub frequency_penalty: f32,
    pub seed: i32, pub grammar_path: *const c_char,
    pub grammar_string: *const c_char,
}
#[repr(C)]
pub struct GenerateConfig {
    pub max_tokens: i32, pub stop: *mut *const c_char, pub stop_count: i32,
    pub sampler: *mut Sampler, pub image_paths: *mut *const c_char,
    pub image_count: i32, pub audio_paths: *mut *const c_char,
    pub audio_count: i32, pub sliding_window: bool, pub sliding_window_n_keep: i32,
}
#[repr(C)]
pub struct GenerateInput {
    pub prompt: *const c_char, pub config: *const GenerateConfig,
    pub on_token: Option<TokenCallback>, pub user_data: *mut c_void,
    pub input_ids: *const i32, pub input_ids_count: i32,
}
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Profile {
    pub ttft: i64, pub media_time: i64, pub prompt_time: i64,
    pub decode_time: i64, pub prompt_tokens: i64, pub generated_tokens: i64,
    pub prefill_speed: f64, pub decoding_speed: f64,
    pub draft_n_total: i64, pub draft_n_accepted: i64,
    pub stop_reason: *const c_char,
}
#[repr(C)]
pub struct GenerateOutput { pub text: *mut c_char, pub profile: Profile }

pub type Init = unsafe extern "C" fn() -> i32;
pub type SetLog = unsafe extern "C" fn(Option<LogCallback>) -> i32;
pub type Register = unsafe extern "C" fn(PluginId, CreatePlugin) -> i32;
pub type Version = unsafe extern "C" fn() -> *const c_char;
pub type PluginVersion = unsafe extern "C" fn(*const c_char) -> *const c_char;
pub type Devices = unsafe extern "C" fn(*const DeviceInput, *mut DeviceOutput) -> i32;
pub type Resolve = unsafe extern "C" fn(*const ResolveInput, *mut ResolveOutput) -> i32;
pub type Free = unsafe extern "C" fn(*mut c_void);
pub type Create = unsafe extern "C" fn(*const CreateInput, *mut *mut Handle) -> i32;
pub type Reset = unsafe extern "C" fn(*mut Handle) -> i32;
pub type Destroy = unsafe extern "C" fn(*mut Handle) -> i32;
pub type Template = unsafe extern "C" fn(*mut Handle, *const TemplateInput, *mut TemplateOutput) -> i32;
pub type Generate = unsafe extern "C" fn(*mut Handle, *const GenerateInput, *mut GenerateOutput) -> i32;

// Every field is a nullable pointer, integer, float, C bool or nullable callback.
macro_rules! zero_default {
    ($($name:ty),+ $(,)?) => { $(impl Default for $name {
        fn default() -> Self { unsafe { std::mem::zeroed() } }
    })+ };
}
zero_default!(DeviceInput, DeviceOutput, ResolveInput, ResolveOutput, ModelConfig,
    CreateInput, ChatMessage, TemplateInput, TemplateOutput, Sampler, GenerateConfig,
    GenerateInput, Profile, GenerateOutput);
