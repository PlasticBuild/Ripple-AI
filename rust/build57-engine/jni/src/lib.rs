//! JNI transport only. Model/tensor execution lives in the Rust inference engine.
mod wire;
mod native_contract;
mod vulkan_capability_contract;
#[cfg(feature = "engine")]
mod native;
