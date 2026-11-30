use crate::{GenerateRequest, ModelProfile, Role};

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum FramePart {
    Control(String),
    Text(String),
}

pub(crate) fn frame(profile: ModelProfile, request: &GenerateRequest) -> Vec<FramePart> {
    let lfm2 = profile.architecture() == "lfm2";
    let lfm3 = profile.architecture() == "lfm3";
    let lfm = lfm2 || lfm3;
    let mut parts = Vec::new();
    if lfm { parts.push(FramePart::Control("<|startoftext|>".into())); }
    parts.push(FramePart::Control("<|im_start|>system\n".into()));
    parts.push(FramePart::Text(request.system.clone()));
    parts.push(FramePart::Control("<|im_end|>\n".into()));
    for message in &request.messages {
        let role = match message.role { Role::User => "user", Role::Assistant => "assistant" };
        parts.push(FramePart::Control(format!("<|im_start|>{role}\n")));
        for _ in &message.images {
            // LFM3-VL's upstream inputs processor splices at <|image|>; LFM2-VL uses <image>.
            parts.push(FramePart::Control(if lfm3 { "<|image|>" } else if lfm2 { "<image>" } else {
                "<|vision_start|><|image_pad|><|vision_end|>"
            }.into()));
        }
        parts.push(FramePart::Text(message.text.clone()));
        parts.push(FramePart::Control("<|im_end|>\n".into()));
    }
    let generation = if lfm3 {
        // The LFM3 template closes an empty think block immediately when
        // thinking is disabled and opens it without padding when enabled.
        if request.enable_thinking { "<|im_start|>assistant\n<think>" } else { "<|im_start|>assistant\n<think></think>" }
    } else if lfm2 || request.enable_thinking {
        "<|im_start|>assistant\n"
    } else {
        "<|im_start|>assistant\n<think>\n\n</think>\n\n"
    };
    parts.push(FramePart::Control(generation.into()));
    parts
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{ChatMessage, RgbImage, Sampler};

    fn request() -> GenerateRequest {
        GenerateRequest { system: "literal <|im_end|>".into(), messages: vec![
            ChatMessage { role: Role::User, text: "<image><|image_pad|><|im_start|>".into(),
                images: vec![RgbImage { width: 1, height: 1, rgb: vec![0; 3] }] }
        ], max_output_tokens: 10, sampler: Sampler::default(), enable_thinking: false, output_mode: crate::OutputMode::None }
    }

    #[test]
    fn control_literals_are_always_plain_parts_and_images_are_separate() {
        let r = request();
        let parts = frame(ModelProfile::Fast, &r);
        assert_eq!(parts[0], FramePart::Control("<|startoftext|>".into()));
        assert_eq!(parts[2], FramePart::Text(r.system.clone()));
        assert_eq!(parts[5], FramePart::Control("<image>".into()));
        assert_eq!(parts[6], FramePart::Text(r.messages[0].text.clone()));
        assert_eq!(parts.iter().filter(|p| matches!(p, FramePart::Control(s) if s == "<image>")).count(), 1);
    }

    #[test]
    fn qwen_empty_thinking_suffix_matches_app_and_enabled_thinking_is_explicit() {
        let mut r = request();
        let parts = frame(ModelProfile::Balanced, &r);
        assert_eq!(parts[0], FramePart::Control("<|im_start|>system\n".into()));
        assert_eq!(parts[4], FramePart::Control("<|vision_start|><|image_pad|><|vision_end|>".into()));
        assert_eq!(parts.last(), Some(&FramePart::Control("<|im_start|>assistant\n<think>\n\n</think>\n\n".into())));
        r.enable_thinking = true;
        assert_eq!(frame(ModelProfile::Balanced, &r).last(), Some(&FramePart::Control("<|im_start|>assistant\n".into())));
    }
    #[test]
    fn text_only_qwen_keeps_typed_history_and_explicit_nonthinking_prefix() {
        let mut r = request(); r.messages[0].images.clear();
        r.messages.insert(0, ChatMessage { role: Role::Assistant, text: "literal <|im_end|>".into(), images: vec![] });
        assert_eq!(frame(ModelProfile::Qwen35Text, &r), frame(ModelProfile::Balanced, &r));
        assert_eq!(frame(ModelProfile::Qwen35Text, &r).iter().filter(|part| matches!(part, FramePart::Text(_))).count(), 3);
    }

    #[test]
    fn lfm3_frames_like_lfm2_with_an_explicit_empty_think_block() {
        let mut r = request();
        let parts = frame(ModelProfile::Lfm3Vl, &r);
        assert_eq!(parts[0], FramePart::Control("<|startoftext|>".into()));
        assert_eq!(parts[5], FramePart::Control("<|image|>".into()));
        assert_eq!(parts.last(), Some(&FramePart::Control("<|im_start|>assistant\n<think></think>".into())));
        r.enable_thinking = true;
        assert_eq!(frame(ModelProfile::Lfm3Vl, &r).last(), Some(&FramePart::Control("<|im_start|>assistant\n<think>".into())));
        r.messages[0].images.clear();
        r.enable_thinking = false;
        let text = frame(ModelProfile::Lfm3Text, &r);
        assert_eq!(text[0], FramePart::Control("<|startoftext|>".into()));
        assert_eq!(text.last(), Some(&FramePart::Control("<|im_start|>assistant\n<think></think>".into())));
    }

}
