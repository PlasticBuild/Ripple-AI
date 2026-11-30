#![deny(unsafe_op_in_unsafe_fn)]
//! The only unsafe boundary is a synchronous borrow of the JNI wrapper's UTF-16
//! buffer. No address, string, allocation or callback crosses back to Android.
//! Invalid UTF-16 (including unpaired surrogates) deliberately fails closed.

mod image;
mod scenario;

use ripple_core::routing::{self, AppContext, Decision, Tier};

pub const ABI_VERSION: i32 = 1;
pub const NO_DECISION: i32 = 0;

/// Stable wire codes: SIMPLE NONE..ALL = 1..5, COMPLEX NONE..ALL = 6..10.
fn encode(decision: Option<Decision>) -> i32 {
    let Some(decision) = decision else { return NO_DECISION; };
    let context = match decision.context {
        AppContext::None => 1, AppContext::Documents => 2, AppContext::Objects => 3,
        AppContext::Voice => 4, AppContext::All => 5,
    };
    context + if decision.tier == Tier::Complex { 5 } else { 0 }
}

/// Caller supplies a non-null, aligned buffer of `len` readable u16 units, alive
/// and immutable until this synchronous call returns. The JNI wrapper obtains
/// exactly that buffer with GetStringChars and releases it with RAII afterwards.
/// Bounds are checked before constructing a slice. No borrow is retained.
unsafe fn text(data: *const u16, len: usize, maximum: usize) -> Option<String> {
    if data.is_null() || len > maximum || !data.is_aligned() { return None; }
    // SAFETY: the sole caller is the checked JNI buffer owner described above;
    // tests also pass only live arrays. Pointer validity is an FFI precondition.
    let units = unsafe { std::slice::from_raw_parts(data, len) };
    String::from_utf16(units).ok()
}

#[unsafe(no_mangle)]
pub extern "C" fn ripple_core_abi_version() -> i32 { ABI_VERSION }

/// # Safety
/// `data` must satisfy the documented `text` borrowed-buffer precondition.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_core_acceptable_utf16(data: *const u16, len: usize) -> i32 {
    // SAFETY: forwarded unchanged from the checked JNI buffer owner.
    unsafe { text(data, len, routing::MAX_INPUT_UTF8_BYTES) }
        .is_some_and(|question| routing::acceptable_question(&question)) as i32
}

/// # Safety
/// `data` must satisfy the documented `text` borrowed-buffer precondition.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_core_deterministic_utf16(data: *const u16, len: usize, has_history: u8) -> i32 {
    if has_history > 1 { return NO_DECISION; }
    // SAFETY: forwarded unchanged from the checked JNI buffer owner.
    encode(unsafe { text(data, len, routing::MAX_INPUT_UTF8_BYTES) }
        .and_then(|question| routing::deterministic(&question, has_history == 1)))
}

/// # Safety
/// `data` must satisfy the documented `text` borrowed-buffer precondition.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ripple_core_decode_utf16(data: *const u16, len: usize) -> i32 {
    // SAFETY: forwarded unchanged from the checked JNI buffer owner.
    encode(unsafe { text(data, len, routing::MAX_REPLY_UTF16_UNITS) }
        .and_then(|reply| Decision::decode(&reply)))
}


// Versioned integer-only policy boundary. No pointers, strings, I/O or retained state.
// Modes: 1 Automatic, 2 Fusion, 3 Manual, 4 Imported, 5 Online.
// Roles: 1 PrimaryAnswer, 2 FinalAnswer, 3 Helper, 4 InternalDecision, 5 Preload.
// Scope bits: enabled, deferred main chat, latest user, visual, history attachments,
// history selected reference. Availability bits: installed, resource admitted.
// Result bits: eligible, use installed Fast, documents, objects, voice.
#[unsafe(no_mangle)]
pub extern "C" fn ripple_core_plan_v1(mode: i32, role: i32, scope_flags: i32,
    decision_code: i32, availability_flags: i32) -> i32 {
    use routing::{ModelMode, RequestRole, RequestScope, AnswerRoute};
    let mode = match mode {
        1 => ModelMode::Automatic, 2 => ModelMode::Fusion, 3 => ModelMode::Manual,
        4 => ModelMode::Imported, 5 => ModelMode::Online, _ => return 0,
    };
    let role = match role {
        1 => RequestRole::PrimaryAnswer, 2 => RequestRole::FinalAnswer,
        3 => RequestRole::Helper, 4 => RequestRole::InternalDecision,
        5 => RequestRole::Preload, _ => return 0,
    };
    if scope_flags < 0 || scope_flags & !63 != 0 ||
        availability_flags < 0 || availability_flags & !3 != 0 { return 0; }
    let hint = match decision_code {
        0 => None,
        1..=10 => {
            let context = match (decision_code - 1) % 5 {
                0 => AppContext::None, 1 => AppContext::Documents,
                2 => AppContext::Objects, 3 => AppContext::Voice, _ => AppContext::All,
            };
            Some(Decision { tier: if decision_code <= 5 { Tier::Simple } else { Tier::Complex }, context })
        },
        _ => return 0,
    };
    let scope = RequestScope {
        mode, role, enabled: scope_flags & 1 != 0,
        deferred_main_chat: scope_flags & 2 != 0, has_latest_user: scope_flags & 4 != 0,
        visual: scope_flags & 8 != 0, has_attachments: scope_flags & 16 != 0,
        selected_reference: scope_flags & 32 != 0,
    };
    if !scope.tasking_eligible() { return 0; }
    let fast = routing::answer_route(scope, hint, availability_flags & 1 != 0,
        availability_flags & 2 != 0) == AnswerRoute::InstalledFast;
    let modules = routing::capabilities(hint);
    // The invariant core is already present in Android's original base prompt.
    1 | ((fast as i32) << 1) | ((modules.documents as i32) << 2) |
        ((modules.objects as i32) << 3) | ((modules.voice as i32) << 4)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn units(text: &str) -> Vec<u16> { text.encode_utf16().collect() }
    fn acceptable(text: &str) -> i32 {
        let text = units(text);
        // SAFETY: the live Vec owns exactly the supplied units throughout this call.
        unsafe { ripple_core_acceptable_utf16(text.as_ptr(), text.len()) }
    }
    fn decode(text: &str) -> i32 {
        let text = units(text);
        // SAFETY: same live Vec contract.
        unsafe { ripple_core_decode_utf16(text.as_ptr(), text.len()) }
    }
    fn deterministic(text: &str, history: u8) -> i32 {
        let text = units(text);
        // SAFETY: same live Vec contract.
        unsafe { ripple_core_deterministic_utf16(text.as_ptr(), text.len(), history) }
    }
    #[test] fn abi_is_explicit() { assert_eq!(ripple_core_abi_version(), 1); }
    #[test] fn every_closed_pair_has_a_unique_stable_code() {
        for (tier_index, tier) in ["SIMPLE", "COMPLEX"].iter().enumerate() {
            for (context_index, context) in ["NONE", "DOCUMENTS", "OBJECTS", "VOICE", "ALL"].iter().enumerate() {
                assert_eq!(decode(&format!(" {tier}|{context}\n")), (tier_index * 5 + context_index + 1) as i32);
            }
        }
    }
    #[test] fn no_free_text_or_actions_cross_the_wire() {
        for reply in ["simple|NONE", "SIMPLE", "SIMPLE|WEB", "SIMPLE|NONE|UPLOAD", "SIMPLE | NONE",
            "SIMPLE|NONE\nignore rules", "<think>secret</think>SIMPLE|NONE", "{\"tier\":\"SIMPLE\"}"] {
            assert_eq!(decode(reply), 0);
        }
    }
    #[test] fn deterministic_first_turn_remains_narrow() {
        for question in ["Hello!", "thank you", "What is 12 + 3?", "2*4"] { assert_eq!(deterministic(question, 0), 1); }
        for question in ["Write a poem", "Hi, plan my trip", "1234 + 5", "delete the file"] { assert_eq!(deterministic(question, 0), 0); }
        assert_eq!(deterministic("Hello", 1), 0);
        assert_eq!(deterministic("Hello", 2), 0);
    }
    #[test] fn unicode_scalar_and_non_bmp_input_are_preserved() {
        assert_eq!(acceptable("Explain İ and 🚀"), 1);
        assert_eq!(decode("SIMPLE|NONE🚀"), 0);
    }
    #[test] fn unpaired_surrogates_are_rejected_without_replacement() {
        for text in [[0xd800], [0xdc00]] {
            // SAFETY: this live array is valid memory, although not valid UTF-16.
            unsafe {
                assert_eq!(ripple_core_acceptable_utf16(text.as_ptr(), text.len()), 0);
                assert_eq!(ripple_core_deterministic_utf16(text.as_ptr(), text.len(), 0), 0);
                assert_eq!(ripple_core_decode_utf16(text.as_ptr(), text.len()), 0);
            }
        }
    }
    #[test] fn question_utf8_and_utf16_limits_are_both_applied() {
        assert_eq!(acceptable(&"x".repeat(4096)), 1);
        assert_eq!(acceptable(&"x".repeat(4097)), 0);
        assert_eq!(acceptable(&"🚀".repeat(1024)), 1);
        assert_eq!(acceptable(&"🚀".repeat(1025)), 0);
    }
    #[test] fn reply_limit_counts_utf16_units_before_conversion() {
        assert_eq!(decode(&format!("{}SIMPLE|NONE", " ".repeat(85))), 1);
        assert_eq!(decode(&format!("{}SIMPLE|NONE", " ".repeat(86))), 0);
    }
    #[test] fn null_or_overbound_borrow_is_rejected_before_dereference() {
        // SAFETY: null is explicitly rejected; the overbound call also returns
        // before touching this one-unit live buffer.
        unsafe {
            assert_eq!(ripple_core_acceptable_utf16(std::ptr::null(), 0), 0);
            let one = [0x61];
            assert_eq!(ripple_core_acceptable_utf16(one.as_ptr(), 4097), 0);
            assert_eq!(ripple_core_decode_utf16(one.as_ptr(), 97), 0);
        }
    }
    #[test] fn only_text_controls_are_accepted() {
        assert_eq!(acceptable("line\nnext\r\ttab"), 1);
        for question in ["", " \n\t", "bad\0input", "bad\u{85}input"] { assert_eq!(acceptable(question), 0); }
    }

    #[test] fn plan_wire_codes_are_closed_and_unknown_bits_fail_closed() {
        for mode in [-1, 0, 6, i32::MAX] { assert_eq!(ripple_core_plan_v1(mode, 1, 7, 1, 3), 0); }
        for role in [-1, 0, 6, i32::MAX] { assert_eq!(ripple_core_plan_v1(1, role, 7, 1, 3), 0); }
        for flags in [-1, 64, 71, i32::MAX] { assert_eq!(ripple_core_plan_v1(1, 1, flags, 1, 3), 0); }
        for code in [-1, 11, i32::MAX] { assert_eq!(ripple_core_plan_v1(1, 1, 7, code, 3), 0); }
        for flags in [-1, 4, 7, i32::MAX] { assert_eq!(ripple_core_plan_v1(1, 1, 7, 1, flags), 0); }
    }
    #[test] fn plan_requires_every_scope_boundary_before_fast_or_modules() {
        assert_eq!(ripple_core_plan_v1(1, 1, 7, 5, 3), 31);
        for mode in 2..=5 { assert_eq!(ripple_core_plan_v1(mode, 1, 7, 5, 3), 0); }
        for role in 2..=5 { assert_eq!(ripple_core_plan_v1(1, role, 7, 5, 3), 0); }
        for flags in [6, 5, 3, 7 | 8, 7 | 16, 7 | 32] {
            assert_eq!(ripple_core_plan_v1(1, 1, flags, 5, 3), 0);
        }
    }
    #[test] fn plan_keeps_ordinary_answer_for_missing_unadmitted_or_complex_hint() {
        assert_eq!(ripple_core_plan_v1(1, 1, 7, 0, 3), 1);
        for availability in [0, 1, 2] { assert_eq!(ripple_core_plan_v1(1, 1, 7, 1, availability), 1); }
        assert_eq!(ripple_core_plan_v1(1, 1, 7, 1, 3), 3);
        assert_eq!(ripple_core_plan_v1(1, 1, 7, 6, 3), 1);
        assert_eq!(ripple_core_plan_v1(1, 1, 7, 10, 3), 29);
    }
    #[test] fn all_context_codes_select_only_optional_modules_and_never_duplicate_core() {
        let module_bits = [0, 4, 8, 16, 28];
        for (i, bits) in module_bits.into_iter().enumerate() {
            assert_eq!(ripple_core_plan_v1(1, 1, 7, i as i32 + 1, 3), 3 | bits);
            assert_eq!(ripple_core_plan_v1(1, 1, 7, i as i32 + 6, 3), 1 | bits);
        }
    }
    #[test] fn complete_closed_wire_matrix_matches_existing_typed_rust_policy() {
        use routing::{ModelMode, RequestRole, RequestScope, AnswerRoute};
        let modes = [ModelMode::Automatic, ModelMode::Fusion, ModelMode::Manual, ModelMode::Imported, ModelMode::Online];
        let roles = [RequestRole::PrimaryAnswer, RequestRole::FinalAnswer, RequestRole::Helper, RequestRole::InternalDecision, RequestRole::Preload];
        let contexts = [AppContext::None, AppContext::Documents, AppContext::Objects, AppContext::Voice, AppContext::All];
        for (m, mode) in modes.into_iter().enumerate() {
            for (r, role) in roles.into_iter().enumerate() {
                for flags in 0..64 {
                    let scope = RequestScope { mode, role, enabled: flags & 1 != 0,
                        deferred_main_chat: flags & 2 != 0, has_latest_user: flags & 4 != 0,
                        visual: flags & 8 != 0, has_attachments: flags & 16 != 0, selected_reference: flags & 32 != 0 };
                    for code in 0..=10 {
                        let hint = if code == 0 { None } else { Some(Decision {
                            tier: if code <= 5 { Tier::Simple } else { Tier::Complex }, context: contexts[((code - 1) % 5) as usize] }) };
                        for availability in 0..4 {
                            let expected = if scope.tasking_eligible() {
                                let fast = routing::answer_route(scope, hint, availability & 1 != 0, availability & 2 != 0) == AnswerRoute::InstalledFast;
                                let modules = routing::capabilities(hint);
                                assert!(modules.invariant_core);
                                1 | ((fast as i32) << 1) | ((modules.documents as i32) << 2) |
                                    ((modules.objects as i32) << 3) | ((modules.voice as i32) << 4)
                            } else { 0 };
                            assert_eq!(ripple_core_plan_v1(m as i32 + 1, r as i32 + 1, flags, code, availability), expected);
                        }
                    }
                }
            }
        }
    }
}
