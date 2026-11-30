use super::*;
use jni::objects::{JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jfloat, jint, jlong, jobjectArray};
use jni::JNIEnv;

fn string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String> {
    env.get_string(value).map(Into::into).map_err(|_| Error::Input)
}
fn strings<'local>(env: &mut JNIEnv<'local>, values: &[String]) -> Result<jobjectArray> {
    let array = env.new_object_array(values.len() as jint, "java/lang/String", JObject::null())
        .map_err(|_| Error::Callback)?;
    for (index, value) in values.iter().enumerate() {
        let s = env.new_string(value).map_err(|_| Error::Callback)?;
        env.set_object_array_element(&array, index as jint, &s).map_err(|_| Error::Callback)?;
        env.delete_local_ref(s).map_err(|_| Error::Callback)?;
    }
    Ok(array.into_raw())
}
fn fail(env: &mut JNIEnv<'_>, error: Error) {
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalStateException", format!("GENIEX_{error:?}"));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_GenieXNativeBridge_initialize(
    mut env: JNIEnv, _: JObject, directory: JString) -> jobjectArray {
    let result = (|| {
        let directory = string(&mut env, &directory)?;
        let runtime = Runtime::initialize(Path::new(&directory))?;
        strings(&mut env, runtime.description())
    })();
    match result { Ok(v) => v, Err(e) => { fail(&mut env, e); std::ptr::null_mut() } }
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_GenieXNativeBridge_load(
    mut env: JNIEnv, _: JObject, request: jlong, model: JString, context: jint,
    threads: jint, batch_threads: jint, batch: jint, micro_batch: jint) -> jlong {
    let result = (|| {
        let model = string(&mut env, &model)?;
        Runtime::existing()?.load(request as u64, Path::new(&model), LoadConfig {
            context, threads, batch_threads, batch, micro_batch,
        })
    })();
    match result { Ok(v) => v as jlong, Err(e) => { fail(&mut env, e); 0 } }
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_GenieXNativeBridge_generate(
    mut env: JNIEnv, _: JObject, session: jlong, request: jlong,
    roles: JObjectArray, contents: JObjectArray, thinking: jboolean, max_tokens: jint,
    temperature: jfloat, top_p: jfloat, top_k: jint, min_p: jfloat,
    repetition_penalty: jfloat, seed: jint, callback: JObject) -> jobjectArray {
    let result = (|| {
        let length = env.get_array_length(&roles).map_err(|_| Error::Input)?;
        if !(1..=64).contains(&length) || env.get_array_length(&contents).map_err(|_| Error::Input)? != length {
            return Err(Error::Input);
        }
        if callback.is_null() { return Err(Error::Input); }
        let mut messages = Vec::new();
        for i in 0..length {
            let role = JString::from(env.get_object_array_element(&roles, i).map_err(|_| Error::Input)?);
            let content = JString::from(env.get_object_array_element(&contents, i).map_err(|_| Error::Input)?);
            messages.push((string(&mut env, &role)?, string(&mut env, &content)?));
            env.delete_local_ref(role).map_err(|_| Error::Callback)?;
            env.delete_local_ref(content).map_err(|_| Error::Callback)?;
        }
        let output = Runtime::existing()?.generate(session as u64, request as u64, &messages,
            thinking != 0, Sampling { max_tokens, temperature, top_p, top_k, min_p, repetition_penalty, seed },
            &mut |delta| {
                env.with_local_frame(8, |env| -> jni::errors::Result<bool> {
                    let text = env.new_string(delta)?;
                    env.call_method(&callback, "onToken", "(Ljava/lang/String;)Z", &[JValue::Object(&text)])?.z()
                }).unwrap_or(false)
            })?;
        strings(&mut env, &[output.text, output.prompt_tokens.to_string(), output.output_tokens.to_string(),
            output.ttft_us.to_string(), output.media_us.to_string(), output.prompt_us.to_string(),
            output.decode_us.to_string(), output.stop_reason])
    })();
    match result { Ok(v) => v, Err(e) => { fail(&mut env, e); std::ptr::null_mut() } }
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_GenieXNativeBridge_cancel(
    _: JNIEnv, _: JObject, session: jlong, request: jlong) -> jboolean {
    Runtime::existing().map(|r| r.cancel(session as u64, request as u64)).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_plasticbuild_ripple_GenieXNativeBridge_close(
    mut env: JNIEnv, _: JObject, session: jlong) -> jboolean {
    match Runtime::existing().and_then(|r| r.close(session as u64)) {
        Ok(()) => 1, Err(e) => { fail(&mut env, e); 0 }
    }
}
