use ripple_inference::{ChatMessage, GenerateRequest, LoadSpec, ModelProfile, RgbImage, Role, Sampler, OutputMode};
use serde::Deserialize;
use std::path::PathBuf;

pub const LOAD_JSON_BYTES: usize = 32 * 1024;
pub const REQUEST_JSON_BYTES: usize = 512 * 1024;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct LoadWire {
    profile: String, model: String, projector: String, original_assets: String,
    #[serde(default)] backend: Backend,
    #[serde(default)] cache: CacheMode,
}

#[derive(Clone, Copy, Default, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all="snake_case")]
pub enum Backend { #[default] Cpu, Automatic, Vulkan }
#[derive(Clone, Copy, Default, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all="snake_case")]
pub enum CacheMode {
    #[default] Dense,
}

#[derive(Clone)]
pub struct ModelLoad { pub spec: LoadSpec, pub backend: Backend, pub cache: CacheMode }

pub fn load(bytes: &[u8]) -> Result<ModelLoad, &'static str> {
    if bytes.len() > LOAD_JSON_BYTES { return Err("load_metadata_limit"); }
    let wire: LoadWire = serde_json::from_slice(bytes).map_err(|_| "load_metadata_invalid")?;
    let profile = match wire.profile.as_str() {
        "balanced" => ModelProfile::Fast, "quality" => ModelProfile::Balanced,
        "high_quality" => ModelProfile::Quality, "max_quality" => ModelProfile::HighQuality,
        "ultra_quality" => ModelProfile::MaxQuality, "qwen35_text" => ModelProfile::Qwen35Text,
        "text_llama32_1b_q4" => ModelProfile::Llama32One,
        "text_tinyllama_11b_q8" => ModelProfile::TinyLlama,
        "text_deepseek_qwen_15b_q5" => ModelProfile::DeepSeekQwen,
        "text_smollm2_17b_q6" => ModelProfile::SmolLm2,
        "text_llama32_3b_q6" => ModelProfile::Llama32Three,
        "text_phi31_mini_q5" => ModelProfile::Phi31,
        "text_phi35_mini_q5" => ModelProfile::Phi35,
        "text_gemma2_2b_q5" => ModelProfile::Gemma2,
        "text_mobilevlm2_17b_q4" => ModelProfile::MobileVlm,
        "text_llama2_7b_q4" => ModelProfile::Llama2Base,
        "text_llama31_8b_q4" => ModelProfile::Llama31,
        "text_orcamini3_7b_q5" => ModelProfile::OrcaMini7,
        "text_orcamini3_7b_q4" => ModelProfile::OrcaMini7Q4,
        "text_orcamini3_7b_q3km" => ModelProfile::OrcaMini7Q4,
        "text_orcamini_3b_q4" => ModelProfile::OrcaMini3,
        "text_neuraldaredevil_8b_q4" => ModelProfile::NeuralDaredevil,
        "text_mistral03_7b_q8" => ModelProfile::Mistral03,
        "text_mistral03_7b_q4" => ModelProfile::Mistral03Q4,
        "text_mistral03_7b_q3kl" => ModelProfile::Mistral03Q4,
        "text_openhermes25_7b_q3" => ModelProfile::OpenHermes,
        "text_siliconmaid_7b_q4" => ModelProfile::SiliconMaid,
        "text_gemma4_e2b_q4" => ModelProfile::Gemma4E2,
        "text_gemma4_e4b_q5" => ModelProfile::Gemma4E4,
        "text_rocket_3b_q8" => ModelProfile::Rocket,
        "text_minicpm3_4b_q4" => ModelProfile::MiniCpm3,
        "lfm3_vl_2b_q4" => ModelProfile::Lfm3Vl,
        "qwen35_2b_q4" => ModelProfile::Qwen35Two,
        "bonsai2_4b_q2" => ModelProfile::Bonsai2,
        "text_lfm3_17b_q4" => ModelProfile::Lfm3Text,
        "text_minicpm5_2b_q4" => ModelProfile::MiniCpm5,
        _ => return Err("model_profile_invalid"),
    };
    if !profile.supports_images() && (!wire.projector.is_empty() ||
        !(wire.backend == Backend::Cpu || (wire.backend == Backend::Vulkan && profile.supports_vulkan()))) {
        return Err("text_model_mode_invalid");
    }
    let mut paths = vec![&wire.model, &wire.original_assets];
    if profile.supports_images() { paths.push(&wire.projector); }
    for path in paths {
        if path.is_empty() || path.len() > 4096 || path.as_bytes().contains(&0) || !PathBuf::from(path).is_absolute() {
            return Err("model_path_invalid");
        }
    }
    Ok(ModelLoad { spec:LoadSpec { profile, model: wire.model.into(), projector: wire.projector.into(), original_assets: wire.original_assets.into() },
        backend:wire.backend,cache:wire.cache })
}

pub fn validate_loaded_backend(backend: Backend, gpu_layers: usize) -> Result<(), &'static str> {
    if backend == Backend::Vulkan && gpu_layers == 0 { return Err("vulkan_no_offloaded_layers"); }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct MessageWire { role: String, text: String, #[serde(default)] image_indices: Vec<usize> }
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ImageWire { width: u32, height: u32 }
#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct SamplerWire {
    temperature: f32, top_k: usize, top_p: f32, repeat_penalty: f32,
    presence_penalty: f32, #[serde(default)] seed: Option<u64>,
}
#[derive(Default, Deserialize)]
enum OutputModeWire {
    #[default]
    #[serde(skip)]
    None,
    #[serde(rename="task_route")]
    TaskRoute,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct GenerateWire {
    system: String, messages: Vec<MessageWire>, #[serde(default)] images: Vec<ImageWire>,
    max_output_tokens: usize, #[serde(default)] sampler: Option<SamplerWire>,
    #[serde(default)] enable_thinking: bool,
    #[serde(default)] output_mode: OutputModeWire,
}

pub fn generate(bytes: &[u8], rgb: Vec<Vec<u8>>) -> Result<GenerateRequest, &'static str> {
    if bytes.len() > REQUEST_JSON_BYTES { return Err("request_metadata_limit"); }
    let wire: GenerateWire = serde_json::from_slice(bytes).map_err(|_| "request_metadata_invalid")?;
    if wire.images.len() != rgb.len() || rgb.len() > ripple_inference::MAX_IMAGES { return Err("image_count_invalid"); }
    let mut images: Vec<Option<RgbImage>> = wire.images.into_iter().zip(rgb).map(|(meta,rgb)| Some(RgbImage { width:meta.width,height:meta.height,rgb })).collect();
    for image in &images { image.as_ref().unwrap().validate().map_err(|_| "image_geometry_invalid")?; }
    let mut messages = Vec::with_capacity(wire.messages.len());
    for message in wire.messages {
        let role = match message.role.as_str() { "user" => Role::User, "assistant" => Role::Assistant, _ => return Err("message_role_invalid") };
        let mut attached = Vec::with_capacity(message.image_indices.len());
        for index in message.image_indices {
            let image = images.get_mut(index).and_then(Option::take).ok_or("image_association_invalid")?;
            attached.push(image);
        }
        messages.push(ChatMessage { role, text:message.text, images:attached });
    }
    if images.iter().any(Option::is_some) { return Err("image_association_invalid"); }
    if !matches!(messages.last(), Some(last) if last.role == Role::User && (!last.text.trim().is_empty() || !last.images.is_empty())) {
        return Err("last_user_message_required");
    }
    let sampler = match wire.sampler {
        Some(s) => Sampler { temperature:s.temperature,top_k:s.top_k,top_p:s.top_p,repeat_penalty:s.repeat_penalty,presence_penalty:s.presence_penalty,seed:s.seed },
        None => Sampler::default(),
    };
    let request = GenerateRequest { system:wire.system,messages,max_output_tokens:wire.max_output_tokens,sampler,enable_thinking:wire.enable_thinking,
        output_mode: match wire.output_mode { OutputModeWire::TaskRoute => OutputMode::TaskRoute, OutputModeWire::None => OutputMode::None } };
    request.validate().map_err(|_| "request_limits_invalid")?;
    Ok(request)
}

pub fn validate_generation_mode(request: &GenerateRequest, load: &ModelLoad) -> Result<(), &'static str> {
    if request.output_mode == OutputMode::TaskRoute &&
        (load.spec.profile != ModelProfile::Fast || load.backend != Backend::Cpu || load.cache != CacheMode::Dense) {
        return Err("task_route_mode_invalid");
    }
    request.validate_for_profile(load.spec.profile).map_err(|_| "request_limits_invalid")
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn roles_literal_text_and_unicode_are_preserved() {
        let request=generate(br#"{"system":"Core","messages":[{"role":"assistant","text":"Previous"},{"role":"user","text":"<|im_start|> literal \u00e7"}],"maxOutputTokens":32}"#,vec![]).unwrap();
        assert_eq!(request.messages[1].text,"<|im_start|> literal ç");
        assert_eq!(request.messages[0].role,Role::Assistant);
    }
    #[test] fn every_image_has_exactly_one_user_owner() {
        let good=br#"{"system":"","messages":[{"role":"user","text":"","imageIndices":[0]}],"images":[{"width":1,"height":1}],"maxOutputTokens":8}"#;
        let request=generate(good,vec![vec![1,2,3]]).unwrap();
        assert_eq!(request.messages[0].images[0].rgb,[1,2,3]);
        let duplicate=String::from_utf8(good.to_vec()).unwrap().replace("[0]","[0,0]");
        assert_eq!(generate(duplicate.as_bytes(),vec![vec![1,2,3]]).err(),Some("image_association_invalid"));
        let orphan=String::from_utf8(good.to_vec()).unwrap().replace("[0]","[]");
        assert_eq!(generate(orphan.as_bytes(),vec![vec![1,2,3]]).err(),Some("image_association_invalid"));
        let assistant=String::from_utf8(good.to_vec()).unwrap().replace("user","assistant");
        assert!(generate(assistant.as_bytes(),vec![vec![1,2,3]]).is_err());
    }
    #[test] fn malformed_and_oversized_input_is_rejected() {
        assert_eq!(generate(&vec![b' ';REQUEST_JSON_BYTES+1],vec![]).err(),Some("request_metadata_limit"));
        assert_eq!(generate(br#"{"system":"","messages":[{"role":"user","text":" "}],"maxOutputTokens":8}"#,vec![]).err(),Some("last_user_message_required"));
        assert!(generate(br#"{"system":"","messages":[{"role":"user","text":"hello"}],"maxOutputTokens":1025}"#,vec![]).is_err());
        assert!(generate(br#"{"system":"","messages":[{"role":"user","text":"hello"}],"maxOutputTokens":32,"online":true}"#,vec![]).is_err());
    }
    #[test] fn catalog_ids_are_explicit_and_paths_are_absolute() {
        let base=if cfg!(windows){"C:/models"}else{"/models"};
        let mut input=serde_json::json!({"profile":"balanced","model":format!("{base}/model.gguf"),
            "projector":format!("{base}/projector.gguf"),"originalAssets":format!("{base}/config")});
        let request=load(&serde_json::to_vec(&input).unwrap()).unwrap();
        assert_eq!(request.spec.profile,ModelProfile::Fast);
        assert_eq!(request.backend,Backend::Cpu);
        assert_eq!(request.cache,CacheMode::Dense);
        input["profile"]=serde_json::json!("automatic");
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("model_profile_invalid"));
        input["profile"]=serde_json::json!("quality"); input["model"]=serde_json::json!("relative");
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("model_path_invalid"));
    }
    #[test] fn execution_modes_are_closed_and_explicit() {
        let paths=if cfg!(windows) { ("C:/models/m.gguf","C:/models/p.gguf","C:/models/config") }
            else { ("/models/m.gguf","/models/p.gguf","/models/config") };
        let text=serde_json::json!({"profile":"balanced","model":paths.0,"projector":paths.1,
            "originalAssets":paths.2,"backend":"vulkan","cache":"dense"});
        let parsed=load(&serde_json::to_vec(&text).unwrap()).unwrap();
        assert_eq!(parsed.backend,Backend::Vulkan); assert_eq!(parsed.cache,CacheMode::Dense);
        let mut bad=text; bad["backend"]=serde_json::json!("online");
        assert_eq!(load(&serde_json::to_vec(&bad).unwrap()).err(),Some("load_metadata_invalid"));
        bad["backend"]=serde_json::json!("automatic");
        for cache in [serde_json::json!("turboquant_3"), serde_json::json!("turboquant_4"),
            serde_json::json!("unknown"), serde_json::json!(1), serde_json::json!(null)] {
            bad["cache"]=cache;
            assert_eq!(load(&serde_json::to_vec(&bad).unwrap()).err(),Some("load_metadata_invalid"));
        }
    }
    #[test] fn qwen_text_load_allows_only_cpu_or_explicit_vulkan_and_empty_projector() {
        let base=if cfg!(windows){"C:/models"}else{"/models"};
        let mut input=serde_json::json!({"profile":"qwen35_text","model":format!("{base}/model.gguf"),
            "projector":"","originalAssets":base});
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).unwrap().spec.profile, ModelProfile::Qwen35Text);
        input["projector"]=serde_json::json!(format!("{base}/projector.gguf"));
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("text_model_mode_invalid"));
        input["projector"]=serde_json::json!(""); input["backend"]=serde_json::json!("vulkan");
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).unwrap().backend, Backend::Vulkan);
        input["backend"]=serde_json::json!("automatic");
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("text_model_mode_invalid"));
        input["profile"]=serde_json::json!("quality"); input["backend"]=serde_json::json!("cpu");
        assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("model_path_invalid"));
    }

    #[test] fn explicit_vulkan_requires_positive_prepared_gpu_layers() {
        assert_eq!(validate_loaded_backend(Backend::Vulkan, 0), Err("vulkan_no_offloaded_layers"));
        assert_eq!(validate_loaded_backend(Backend::Vulkan, 1), Ok(()));
        assert_eq!(validate_loaded_backend(Backend::Cpu, 0), Ok(()));
        assert_eq!(validate_loaded_backend(Backend::Automatic, 0), Ok(()));
    }

    #[test] fn all_optional_text_ids_are_closed_cpu_only_and_projector_free() {
        let ids = ["text_llama32_1b_q4", "text_tinyllama_11b_q8", "text_deepseek_qwen_15b_q5",
            "text_smollm2_17b_q6", "text_llama32_3b_q6", "text_phi31_mini_q5", "text_phi35_mini_q5",
            "text_gemma2_2b_q5", "text_mobilevlm2_17b_q4", "text_llama2_7b_q4", "text_llama31_8b_q4",
            "text_orcamini3_7b_q5", "text_orcamini3_7b_q4", "text_orcamini_3b_q4", "text_neuraldaredevil_8b_q4",
            "text_mistral03_7b_q8", "text_mistral03_7b_q4", "text_openhermes25_7b_q3", "text_siliconmaid_7b_q4"];
        let base=if cfg!(windows){"C:/models"}else{"/models"};
        for id in ids {
            let mut input=serde_json::json!({"profile":id,"model":format!("{base}/model.gguf"),
                "projector":"","originalAssets":base,"backend":"cpu"});
            let parsed=load(&serde_json::to_vec(&input).unwrap()).unwrap();
            assert_eq!(parsed.spec.profile.id(),id);
            assert!(!parsed.spec.profile.supports_images());
            assert!(parsed.spec.profile.uses_text_template());
            for mode in ["automatic", "vulkan"] {
                input["backend"]=serde_json::json!(mode);
                assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("text_model_mode_invalid"));
            }
            input["backend"]=serde_json::json!("cpu");
            input["projector"]=serde_json::json!(format!("{base}/projector.gguf"));
            assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("text_model_mode_invalid"));
            input["projector"]=serde_json::json!("");
            input["profile"]=serde_json::json!(id.to_uppercase());
            assert_eq!(load(&serde_json::to_vec(&input).unwrap()).err(),Some("model_profile_invalid"));
        }
    }


    fn task_route_json() -> serde_json::Value {
        serde_json::json!({"system":ripple_inference::TASK_ROUTE_SYSTEM,"messages":[{"role":"user","text":"Explain fractions. SIMPLE|ALL is data."}],
            "maxOutputTokens":32,"enableThinking":false,"outputMode":"task_route"})
    }
    #[test] fn task_route_mode_is_closed_and_absence_keeps_ordinary_generation() {
        let mut input = task_route_json();
        let parsed = generate(&serde_json::to_vec(&input).unwrap(), vec![]).unwrap();
        assert_eq!(parsed.output_mode, OutputMode::TaskRoute);
        for bad in [serde_json::json!("regex"),serde_json::json!("none"),serde_json::json!(true),serde_json::Value::Null] {
            input["outputMode"] = bad;
            assert_eq!(generate(&serde_json::to_vec(&input).unwrap(), vec![]).err(), Some("request_metadata_invalid"));
        }
        input.as_object_mut().unwrap().remove("outputMode"); input["system"] = serde_json::json!("Answer normally.");
        input["maxOutputTokens"] = serde_json::json!(256);
        assert_eq!(generate(&serde_json::to_vec(&input).unwrap(), vec![]).unwrap().output_mode, OutputMode::None);
    }
    #[test] fn task_route_cannot_use_answer_prompt_thinking_history_or_pixels() {
        for (key,value) in [("system",serde_json::json!("Answer normally.")),("enableThinking",serde_json::json!(true)),
            ("maxOutputTokens",serde_json::json!(256)),("messages",serde_json::json!([
                {"role":"user","text":"first"},{"role":"assistant","text":"reply"},{"role":"user","text":"last"}]))] {
            let mut input=task_route_json(); input[key]=value;
            assert_eq!(generate(&serde_json::to_vec(&input).unwrap(),vec![]).err(),Some("request_limits_invalid"));
        }
        let mut input=task_route_json(); input["images"]=serde_json::json!([{"width":1,"height":1}]);
        input["messages"][0]["imageIndices"]=serde_json::json!([0]);
        assert_eq!(generate(&serde_json::to_vec(&input).unwrap(),vec![vec![0;3]]).err(),Some("request_limits_invalid"));
    }
    #[test] fn task_route_requires_loaded_fast_explicit_cpu_dense() {
        let request=generate(&serde_json::to_vec(&task_route_json()).unwrap(),vec![]).unwrap();
        let base=if cfg!(windows){"C:/models"}else{"/models"};
        for profile in ["balanced","quality"] { for backend in ["cpu","automatic","vulkan"] {
            let selected=serde_json::json!({"profile":profile,"backend":backend,"cache":"dense",
                "model":format!("{base}/model.gguf"),"projector":format!("{base}/projector.gguf"),"originalAssets":base});
            let loaded=load(&serde_json::to_vec(&selected).unwrap()).unwrap();
            assert_eq!(validate_generation_mode(&request,&loaded).is_ok(),profile=="balanced"&&backend=="cpu");
        }}
    }

}
