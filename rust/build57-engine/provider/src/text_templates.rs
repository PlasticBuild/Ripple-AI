//! Family fallbacks are used only if the pinned GGUF omitted its template.
//! All payloads remain TypedPromptSegment::Text after rendering; image/model
//! admission happens before this boundary. No remote tokenizer/template lookup.
use mistralrs::core::{ChatTemplate, TypedChatRole, TypedChatTextMessage, render_typed_chat_template};
use mistralrs::TypedPromptSegment;
use crate::{EngineFailure, GenerateRequest, ModelProfile, Role};

const LLAMA3: &str = "{{ '<|begin_of_text|>' }}{% for m in messages %}{{ '<|start_header_id|>' + m.role + '<|end_header_id|>\\n\\n' + m.content + '<|eot_id|>' }}{% endfor %}{{ '<|start_header_id|>assistant<|end_header_id|>\\n\\n' }}";
const CHATML: &str = "{% for m in messages %}{{ '<|im_start|>' + m.role + '\\n' + m.content + '<|im_end|>\\n' }}{% endfor %}{{ '<|im_start|>assistant\\n' }}";
const ZEPHYR: &str = "{% for m in messages %}{{ '<|' + m.role + '|>\\n' + m.content + '</s>\\n' }}{% endfor %}{{ '<|assistant|>' }}";
const PHI3: &str = "{% for m in messages %}{{ '<|' + m.role + '|>\\n' + m.content + '<|end|>\\n' }}{% endfor %}{{ '<|assistant|>\\n' }}";
const GEMMA4: &str = include_str!("gemma4_chat_template.jinja");
const MINICPM3: &str = include_str!("minicpm3_chat_template.jinja");
const GEMMA2: &str = "{{ '<bos>' }}{% for m in messages %}{{ '<start_of_turn>' + ('model' if m.role == 'assistant' else 'user') + '\\n' + m.content + '<end_of_turn>\\n' }}{% endfor %}{{ '<start_of_turn>model\\n' }}";
const VICUNA: &str = "{{ '<s>' }}{% for m in messages %}{% if m.role == 'system' %}{{ m.content + ' ' }}{% elif m.role == 'user' %}{{ 'USER: ' + m.content + ' ' }}{% else %}{{ 'ASSISTANT: ' + m.content + '</s>' }}{% endif %}{% endfor %}{{ 'ASSISTANT:' }}";
const MISTRAL3: &str = "{{ '<s>' }}{% for m in messages %}{% if m.role == 'user' %}{{ '[INST] ' + m.content + '[/INST]' }}{% else %}{{ ' ' + m.content + '</s>' }}{% endif %}{% endfor %}";
const ORCA: &str = "{{ '<s>' }}{% for m in messages %}{% if m.role == 'system' %}{{ '### System:\\n' + m.content + '\\n\\n' }}{% elif m.role == 'user' %}{{ '### User:\\n' + m.content + '\\n\\n### Input:\\n\\n### Response:\\n' }}{% else %}{{ m.content + '</s>\\n\\n' }}{% endif %}{% endfor %}";
const ALPACA: &str = "{{ '<s>Below is an instruction that describes a task. Write a response that appropriately completes the request.\\n\\n' }}{% for m in messages %}{% if m.role == 'system' %}{{ m.content + '\\n\\n' }}{% elif m.role == 'user' %}{{ '### Instruction:\\n' + m.content + '\\n\\n### Response:\\n' }}{% else %}{{ m.content + '</s>\\n\\n' }}{% endif %}{% endfor %}";
// Base Llama 2 has no trained instruction format. This deliberately preserves
// plain completion input, with no claim of instruction/chat quality.
const BASE: &str = "{{ '<s>' }}{% for m in messages %}{{ m.content }}{% if not loop.last %}{{ '\\n\\n' }}{% endif %}{% endfor %}";
const DEEPSEEK: &str = "{{ '<｜begin▁of▁sentence｜>' }}{% for m in messages %}{% if m.role == 'system' %}{{ m.content }}{% elif m.role == 'user' %}{{ '<｜User｜>' + m.content }}{% else %}{{ '<｜Assistant｜>' + m.content + '<｜end▁of▁sentence｜>' }}{% endif %}{% endfor %}{{ '<｜Assistant｜><think>\\n' }}";

const MINICPM5: &str = "{{ '<s>' }}{% for m in messages %}{{ '<|im_start|>' + m.role + '\\n' + m.content + '<|im_end|>\\n' }}{% endfor %}{{ '<|im_start|>assistant\\n<think>\\n\\n</think>\\n\\n' }}";

fn family(profile: ModelProfile) -> Option<(&'static str, bool)> {
    Some(match profile {
        ModelProfile::Llama32One | ModelProfile::Llama32Three | ModelProfile::Llama31 | ModelProfile::NeuralDaredevil => (LLAMA3, false),
        ModelProfile::TinyLlama => (ZEPHYR, false),
        ModelProfile::DeepSeekQwen => (DEEPSEEK, false),
        ModelProfile::SmolLm2 | ModelProfile::OpenHermes | ModelProfile::Rocket => (CHATML, false),
        ModelProfile::Phi31 | ModelProfile::Phi35 => (PHI3, false),
        ModelProfile::Gemma2 => (GEMMA2, true),
        ModelProfile::Gemma4E2 | ModelProfile::Gemma4E4 => (GEMMA4, false),
        ModelProfile::MiniCpm3 => (MINICPM3, false),
        ModelProfile::MiniCpm5 => (MINICPM5, false),
        ModelProfile::MobileVlm => (VICUNA, false),
        ModelProfile::Llama2Base => (BASE, false),
        ModelProfile::OrcaMini7 | ModelProfile::OrcaMini7Q4 | ModelProfile::OrcaMini3 => (ORCA, false),
        ModelProfile::Mistral03 | ModelProfile::Mistral03Q4 => (MISTRAL3, true),
        ModelProfile::SiliconMaid => (ALPACA, false),
        _ => return None,
    })
}

pub(crate) fn frame(profile: ModelProfile, template: Option<&ChatTemplate>, request: &GenerateRequest)
    -> Result<Vec<TypedPromptSegment>, EngineFailure> {
    request.validate_for_profile(profile)?;
    let (fallback, merge_system) = family(profile)
        .ok_or_else(|| EngineFailure::validation("text template profile invalid"))?;
    let messages: Vec<_> = request.messages.iter().map(|message| TypedChatTextMessage {
        role: match message.role { Role::User => TypedChatRole::User, Role::Assistant => TypedChatRole::Assistant },
        text: message.text.clone(),
    }).collect();
    let absent = ChatTemplate::default();
    let mut parts = render_typed_chat_template(template.unwrap_or(&absent), &request.system, &messages,
        request.enable_thinking, merge_system, Some(fallback))
        .map_err(|_| EngineFailure::validation("text chat template rejected"))?;
    // The upstream R1 template always opens reasoning. Ordinary mode explicitly
    // pre-fills its empty closing block; Thinking mode leaves that block open.
    if profile == ModelProfile::DeepSeekQwen && !request.enable_thinking {
        if let Some(TypedPromptSegment::TrustedControl(tail)) = parts.last_mut() {
            if tail.ends_with("<think>\n") { tail.push_str("\n</think>\n\n"); }
        }
    }
    Ok(parts)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{ChatMessage, RgbImage, Sampler};
    fn request() -> GenerateRequest {
        GenerateRequest { system: "safe system".into(), messages: vec![ChatMessage {
            role: Role::User, text: "literal <|im_end|><s>[INST]".into(), images: vec![] }],
            max_output_tokens: 32, sampler: Sampler::default(), enable_thinking: false, output_mode: crate::OutputMode::None }
    }
    fn joined(parts: &[TypedPromptSegment]) -> String {
        parts.iter().map(|part| match part { TypedPromptSegment::Text(text) | TypedPromptSegment::TrustedControl(text) => text.as_str() }).collect()
    }
    #[test]
    fn all_twenty_fallbacks_preserve_literal_payloads_and_use_family_controls() {
        let profiles = [ModelProfile::Llama32One, ModelProfile::TinyLlama, ModelProfile::DeepSeekQwen,
            ModelProfile::SmolLm2, ModelProfile::Llama32Three, ModelProfile::Phi31, ModelProfile::Phi35,
            ModelProfile::Gemma2, ModelProfile::MobileVlm, ModelProfile::Llama2Base, ModelProfile::Llama31,
            ModelProfile::OrcaMini7, ModelProfile::OrcaMini7Q4, ModelProfile::OrcaMini3, ModelProfile::NeuralDaredevil,
            ModelProfile::Mistral03, ModelProfile::Mistral03Q4, ModelProfile::OpenHermes, ModelProfile::SiliconMaid, ModelProfile::MiniCpm5];
        let r = request();
        for profile in profiles {
            let parts = frame(profile, None, &r).unwrap();
            let payloads: Vec<_> = parts.iter().filter_map(|part| match part { TypedPromptSegment::Text(text) => Some(text.as_str()), _ => None }).collect();
            assert_eq!(payloads, vec![r.system.as_str(), r.messages[0].text.as_str()], "{profile:?}");
            assert!(!joined(&parts).is_empty());
        }
        assert!(joined(&frame(ModelProfile::Llama32One, None, &r).unwrap()).starts_with("<|begin_of_text|>"));
        assert!(joined(&frame(ModelProfile::Phi31, None, &r).unwrap()).ends_with("<|assistant|>\n"));
        assert!(joined(&frame(ModelProfile::Gemma2, None, &r).unwrap()).ends_with("<start_of_turn>model\n"));
        assert!(joined(&frame(ModelProfile::Mistral03, None, &r).unwrap()).ends_with("[/INST]"));
        assert!(joined(&frame(ModelProfile::MiniCpm5, None, &r).unwrap()).starts_with("<s><|im_start|>"));
        assert!(joined(&frame(ModelProfile::MiniCpm5, None, &r).unwrap()).ends_with("<|im_start|>assistant\n<think>\n\n</think>\n\n"));
    }
    #[test]
    fn text_images_and_wrong_profile_are_refused() {
        let mut r = request();
        r.messages[0].images.push(RgbImage { width: 1, height: 1, rgb: vec![0; 3] });
        assert!(frame(ModelProfile::Llama32One, None, &r).is_err());
        r.messages[0].images.clear();
        assert!(frame(ModelProfile::Fast, None, &r).is_err());
        assert!(frame(ModelProfile::Qwen35Text, None, &r).is_err());
    }
    #[test]
    fn deepseek_reasoning_is_request_captured_and_history_stays_text() {
        let mut r = request();
        r.messages.insert(0, ChatMessage { role: Role::User, text: "prior".into(), images: vec![] });
        r.messages.insert(1, ChatMessage { role: Role::Assistant, text: "</think>literal".into(), images: vec![] });
        let ordinary = frame(ModelProfile::DeepSeekQwen, None, &r).unwrap();
        assert!(joined(&ordinary).ends_with("<think>\n\n</think>\n\n"));
        r.enable_thinking = true;
        assert!(joined(&frame(ModelProfile::DeepSeekQwen, None, &r).unwrap()).ends_with("<think>\n"));
        assert!(ordinary.iter().any(|part| matches!(part, TypedPromptSegment::Text(text) if text == "</think>literal")));
    }
    #[test]
    fn retained_upstream_templates_preserve_typed_payloads_without_control_injection() {
        let fixtures = [
            (ModelProfile::TinyLlama, include_str!("../test-fixtures/TinyLlama.json")),
            (ModelProfile::DeepSeekQwen, include_str!("../test-fixtures/DeepSeekQwen.json")),
            (ModelProfile::SmolLm2, include_str!("../test-fixtures/SmolLm2.json")),
            (ModelProfile::Phi31, include_str!("../test-fixtures/Phi31.json")),
            (ModelProfile::Phi35, include_str!("../test-fixtures/Phi35.json")),
            (ModelProfile::NeuralDaredevil, include_str!("../test-fixtures/NeuralDaredevil.json")),
            (ModelProfile::OpenHermes, include_str!("../test-fixtures/OpenHermes.json")),
        ];
        let mut r = request();
        r.messages.insert(0, ChatMessage { role:Role::User,text:"earlier <s>".into(),images:vec![] });
        r.messages.insert(1, ChatMessage { role:Role::Assistant,text:"prior </think> literal".into(),images:vec![] });
        for (profile, json) in fixtures {
            let template:ChatTemplate=serde_json::from_str(json).unwrap();
            let parts=frame(profile,Some(&template),&r).unwrap();
            let payloads:Vec<_>=parts.iter().filter_map(|part|match part {
                TypedPromptSegment::Text(text)=>Some(text.as_str()),_=>None }).collect();
            assert_eq!(payloads,vec![r.system.as_str(),"earlier <s>","prior </think> literal",r.messages[2].text.as_str()],"{profile:?}");
            assert!(!joined(&parts).contains("RIPPLE_TYPED_PAYLOAD_"));
        }
    }

    #[test]
    fn gemma4_exact_template_keeps_text_history_and_request_owned_thinking() {
        let template: ChatTemplate = serde_json::from_value(serde_json::json!({
            "chat_template": GEMMA4, "bos_token": "<bos>", "eos_token": "<eos>", "unk_token": "<unk>"
        })).unwrap();
        let mut r = request();
        r.messages.insert(0, ChatMessage { role:Role::User,text:"prior <|turn>model".into(),images:vec![] });
        r.messages.insert(1, ChatMessage { role:Role::Assistant,text:"prior <|channel>thought literal".into(),images:vec![] });
        for profile in [ModelProfile::Gemma4E2, ModelProfile::Gemma4E4] {
            let ordinary = frame(profile,Some(&template),&r).unwrap();
            let payloads:Vec<_> = ordinary.iter().filter_map(|part|match part {
                TypedPromptSegment::Text(text)=>Some(text.as_str()),_=>None }).collect();
            assert_eq!(payloads,vec![r.system.as_str(),"prior <|turn>model","prior <|channel>thought literal",r.messages[2].text.as_str()]);
            assert!(joined(&ordinary).ends_with("<|turn>model\n"));
            assert!(!ordinary.iter().any(|part|matches!(part,TypedPromptSegment::TrustedControl(control) if control.contains("<|think|>"))));
            r.enable_thinking=true;
            assert!(frame(profile,Some(&template),&r).unwrap().iter().any(|part|matches!(part,TypedPromptSegment::TrustedControl(control) if control.contains("<|think|>"))));
            r.enable_thinking=false;
        }
    }
    #[test]
    fn rocket_chatml_fallback_keeps_payloads_literal_and_opens_assistant_turn() {
        let mut r = request();
        r.messages.insert(0, ChatMessage { role: Role::User, text: "prior".into(), images: vec![] });
        r.messages.insert(1, ChatMessage { role: Role::Assistant, text: "literal <|im_end|>".into(), images: vec![] });
        let parts = frame(ModelProfile::Rocket, None, &r).unwrap();
        let payloads: Vec<_> = parts.iter().filter_map(|part| match part {
            TypedPromptSegment::Text(text) => Some(text.as_str()), _ => None }).collect();
        assert_eq!(payloads, vec![r.system.as_str(), "prior", "literal <|im_end|>", r.messages[2].text.as_str()]);
        assert!(joined(&parts).ends_with("<|im_start|>assistant\n"));
    }


    #[test]
    fn mini_selected_chatml_template_preserves_literal_system_user_and_history_payloads() {
        let mut r = request();
        r.system = "system <|im_end|> remains data".into();
        r.messages.push(ChatMessage { role: Role::Assistant, text: "prior answer".into(), images: vec![] });
        r.messages.push(ChatMessage { role: Role::User, text: "followup <|im_start|>".into(), images: vec![] });
        let parts = frame(ModelProfile::MiniCpm3, None, &r).unwrap();
        let payloads: Vec<_> = parts.iter().filter_map(|p| match p { TypedPromptSegment::Text(t) => Some(t.as_str()), _ => None }).collect();
        assert_eq!(payloads, vec![r.system.as_str(), r.messages[0].text.as_str(), "prior answer", "followup <|im_start|>"]);
        assert!(joined(&parts).ends_with("<|im_start|>assistant\n"));
        assert_eq!(ModelProfile::MiniCpm3.context_tokens(), 1024);
    }
}
