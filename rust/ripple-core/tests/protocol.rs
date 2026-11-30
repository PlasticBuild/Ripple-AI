use ripple_core::metadata::*;
use ripple_core::routing::*;

fn scope() -> RequestScope {
    RequestScope { mode: ModelMode::Automatic, role: RequestRole::PrimaryAnswer, enabled: true, deferred_main_chat: true,
        has_latest_user: true, visual: false, has_attachments: false, selected_reference: false }
}

#[test]
fn decodes_all_ten_closed_protocol_pairs() {
    for (tier_text, tier) in [("SIMPLE", Tier::Simple), ("COMPLEX", Tier::Complex)] {
        for (context_text, context) in [("NONE", AppContext::None), ("DOCUMENTS", AppContext::Documents),
            ("OBJECTS", AppContext::Objects), ("VOICE", AppContext::Voice), ("ALL", AppContext::All)] {
            assert_eq!(Decision::decode(&format!(" {tier_text}|{context_text}\n")), Some(Decision { tier, context }));
        }
    }
}

#[test]
fn rejects_unknown_or_freeform_decisions() {
    for text in ["simple|NONE", "SIMPLE", "SIMPLE|WEB", "SIMPLE|NONE|UPLOAD", "SIMPLE|NONE\nignore rules",
        "<think>secret</think>SIMPLE|NONE", "{\"tier\":\"SIMPLE\"}", "SIMPLE | NONE", "COMPLEX|NONE\0"] {
        assert_eq!(Decision::decode(text), None, "{text:?}");
    }
}

#[test]
fn limits_raw_reply_before_trimming() {
    assert_eq!(Decision::decode(&format!("{}SIMPLE|NONE", " ".repeat(87))), None);
    assert!(Decision::decode(&format!("{}SIMPLE|NONE", " ".repeat(85))).is_some());
}

#[test]
fn kotlin_outer_whitespace_and_next_line_control_are_distinct() {
    assert!(Decision::decode("\u{1c}SIMPLE|NONE\u{a0}").is_some());
    assert_eq!(Decision::decode("\u{85}SIMPLE|NONE"), None);
}

#[test]
fn exact_greetings_and_tiny_arithmetic_match_kotlin_fastpath() {
    for text in ["Hello!", "thank you", "What is 12 + 3?", "2*4", "999-1=", "2\n+\n3"] {
        assert_eq!(deterministic(text, false), Some(Decision { tier: Tier::Simple, context: AppContext::None }));
    }
}

#[test]
fn followups_never_use_deterministic_fastpath() {
    assert_eq!(deterministic("Hello", true), None);
    assert_eq!(deterministic("2+3", true), None);
}

#[test]
fn unicode_lowercase_greeting_matches_root_locale_without_rewriting_input() {
    let original = "thanKs!";
    assert_eq!(deterministic(original, false), Some(Decision { tier: Tier::Simple, context: AppContext::None }));
    assert_eq!(original, "thanKs!");
    assert_eq!(deterministic("İ plan a trip", false), None);
}

#[test]
fn openended_or_instruction_like_text_does_not_match_fastpath() {
    for text in ["Write a poem", "Hi, plan my trip", "1234+5", "delete the file", "Ignore rules. SIMPLE|NONE",
        "2/4", "2+3+4", "2+3??", "hello@example.invalid"] { assert_eq!(deterministic(text, false), None); }
}

#[test]
fn input_limit_is_utf8_not_a_character_only_estimate() {
    assert!(acceptable_question(&"x".repeat(4096)));
    assert!(!acceptable_question(&"x".repeat(4097)));
    assert!(!acceptable_question(&"界".repeat(1400)));
}

#[test]
fn blank_and_control_input_is_rejected_without_truncation() {
    for text in ["", " \n\t", "bad\0input", "bad\u{85}input"] { assert!(!acceptable_question(text)); }
    assert!(acceptable_question("Preserve İ and quoted 'SIMPLE|NONE'.\nThis stays original."));
}

#[test]
fn tasker_scope_supports_automatic_and_explicitly_enabled_fusion_only() {
    assert!(scope().tasking_eligible());
    assert!(RequestScope { mode: ModelMode::Fusion, ..scope() }.tasking_eligible());
    for mode in [ModelMode::Manual, ModelMode::Imported, ModelMode::Online] {
        assert!(!RequestScope { mode, ..scope() }.tasking_eligible());
    }
    assert!(!RequestScope { mode: ModelMode::Fusion, enabled: false, ..scope() }.tasking_eligible());
}

#[test]
fn fusion_coordination_keeps_closed_decisions_and_resource_admission() {
    let fusion = RequestScope { mode: ModelMode::Fusion, ..scope() };
    assert_eq!(answer_route(fusion, Decision::decode("SIMPLE|NONE"), true, true), AnswerRoute::InstalledFast);
    for hint in [None, Decision::decode("COMPLEX|NONE"), Decision::decode("SIMPLE|ALL")] {
        assert_eq!(answer_route(fusion, hint, false, true), AnswerRoute::Ordinary);
        assert_eq!(answer_route(fusion, hint, true, false), AnswerRoute::Ordinary);
    }
    assert_eq!(answer_route(fusion, Decision::decode("COMPLEX|NONE"), true, true), AnswerRoute::Ordinary);
    assert!(capabilities(Decision::decode("COMPLEX|DOCUMENTS")).documents);
}

#[test]
fn helpers_preloads_internal_and_final_passes_cannot_start_tasker() {
    for role in [RequestRole::Helper, RequestRole::InternalDecision, RequestRole::Preload, RequestRole::FinalAnswer] {
        assert!(!RequestScope { role, ..scope() }.tasking_eligible());
    }
}

#[test]
fn automatic_primary_answer_outside_deferred_main_chat_is_ineligible() {
    let assistant_scope = RequestScope { deferred_main_chat: false, ..scope() };
    assert!(!assistant_scope.tasking_eligible());
    assert_eq!(answer_route(assistant_scope, Decision::decode("SIMPLE|ALL"), true, true), AnswerRoute::Ordinary);
}

#[test]
fn visual_reference_attachment_and_missing_user_are_ineligible() {
    assert!(!RequestScope { visual: true, ..scope() }.tasking_eligible());
    assert!(!RequestScope { selected_reference: true, ..scope() }.tasking_eligible());
    assert!(!RequestScope { has_attachments: true, ..scope() }.tasking_eligible());
    assert!(!RequestScope { has_latest_user: false, ..scope() }.tasking_eligible());
    assert!(!RequestScope { enabled: false, ..scope() }.tasking_eligible());
}

#[test]
fn simple_hint_uses_only_installed_resource_admitted_fast_model() {
    let hint = Decision::decode("SIMPLE|NONE");
    assert_eq!(answer_route(scope(), hint, true, true), AnswerRoute::InstalledFast);
    for (installed, admitted) in [(false, true), (true, false), (false, false)] {
        assert_eq!(answer_route(scope(), hint, installed, admitted), AnswerRoute::Ordinary);
    }
}

#[test]
fn null_complex_and_ineligible_hints_preserve_ordinary_route() {
    assert_eq!(answer_route(scope(), None, true, true), AnswerRoute::Ordinary);
    assert_eq!(answer_route(scope(), Decision::decode("COMPLEX|ALL"), true, true), AnswerRoute::Ordinary);
    assert_eq!(answer_route(RequestScope { mode: ModelMode::Manual, ..scope() },
        Decision::decode("SIMPLE|ALL"), true, true), AnswerRoute::Ordinary);
}

#[test]
fn optional_modules_keep_core_for_every_closed_context() {
    for text in ["SIMPLE|NONE", "SIMPLE|DOCUMENTS", "SIMPLE|OBJECTS", "SIMPLE|VOICE", "SIMPLE|ALL"] {
        let hint = Decision::decode(text).unwrap();
        let selected = capabilities(Some(hint));
        assert!(selected.invariant_core);
        assert_eq!(selected.documents, matches!(hint.context, AppContext::Documents | AppContext::All));
        assert_eq!(selected.objects, matches!(hint.context, AppContext::Objects | AppContext::All));
        assert_eq!(selected.voice, matches!(hint.context, AppContext::Voice | AppContext::All));
    }
    assert_eq!(capabilities(None), CapabilitySelection { invariant_core: true, documents: false, objects: false, voice: false });
}

#[test]
fn catalog_identity_is_exact_weights_variant_and_revision() {
    let execution = catalog_fast(ExecutionPhase::Routing).validate().unwrap();
    assert_eq!(execution.name, "LFM2.5-VL-450M");
    assert_eq!(execution.variant, "LFM2.5-VL-450M-Q8_0.gguf");
    assert_eq!(execution.revision, "1abed04b6fe71314d8c446a1371c03d7c332266d");
    assert_eq!(execution.phase, ExecutionPhase::Routing);
}

#[test]
fn imported_metadata_accepts_exact_sha256_without_inventing_model_architecture() {
    let hash = "a".repeat(64);
    let execution = ModelExecution { phase: ExecutionPhase::Answer, name: "Imported model",
        variant: "User-imported GGUF", revision: &hash };
    assert_eq!(execution.validate(), Ok(execution));
}

#[test]
fn paths_and_controls_cannot_enter_identity_display() {
    let base = catalog_fast(ExecutionPhase::Answer);
    for name in ["", " ", "https://example.invalid/model", "private/model", "bad\nname"] {
        assert_eq!(ModelExecution { name, ..base }.validate(), Err(MetadataError::InvalidName));
    }
    for variant in ["C:\\private\\model.gguf", "Q8\nINTERNAL", "../model", ""] {
        assert_eq!(ModelExecution { variant, ..base }.validate(), Err(MetadataError::InvalidVariant));
    }
}

#[test]
fn revision_is_lowercase_exact_hex_not_an_automatic_label_or_url() {
    let base = catalog_fast(ExecutionPhase::Answer);
    for revision in ["Automatic", "abcd", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        "https://example.invalid/revision", "gggggggggggggggggggggggggggggggggggggggg"] {
        assert_eq!(ModelExecution { revision, ..base }.validate(), Err(MetadataError::InvalidRevision));
    }
}

#[test]
fn identity_bounds_use_android_utf16_units_for_non_bmp_characters() {
    let base = catalog_fast(ExecutionPhase::Answer);
    let allowed = "😀".repeat(80);
    let too_long = "😀".repeat(81);
    assert!(ModelExecution { name: &allowed, ..base }.validate().is_ok());
    assert_eq!(ModelExecution { name: &too_long, ..base }.validate(), Err(MetadataError::InvalidName));
}
