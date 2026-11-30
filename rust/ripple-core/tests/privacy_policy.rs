use ripple_core::privacy_policy::*;

fn request<'a>(query: &'a str, fingerprint: &'a str) -> GhostSearchRequest<'a> {
    GhostSearchRequest::prepare(query, fingerprint, false, true, true, None).unwrap()
}

fn checkpoint(fingerprint: &str) -> SearchCheckpoint<'_> {
    SearchCheckpoint { owner_active: true, local_only: false, fingerprint }
}

#[test]
fn ghost_default_is_off_and_explicit_choices_survive_fresh_owners() {
    assert_eq!(fresh_chat_mode(None), ChatMode::Ordinary);
    assert_eq!(fresh_chat_mode(Some(false)), ChatMode::Ordinary);
    assert_eq!(fresh_chat_mode(Some(true)), ChatMode::Ghost);
}

#[test]
fn enabling_default_requires_existing_replacement_guard_without_overriding_it() {
    assert_eq!(change_ghost_default(false, Some(ChatMode::Ordinary), true, false),
        DefaultChange { keep_on: false, replace_current_with: None });
    assert_eq!(change_ghost_default(false, Some(ChatMode::Ordinary), true, true),
        DefaultChange { keep_on: true, replace_current_with: Some(ChatMode::Ghost) });
    assert_eq!(change_ghost_default(false, None, true, false),
        DefaultChange { keep_on: true, replace_current_with: None });
}

#[test]
fn turning_saved_default_off_does_not_deprivatize_current_ghost() {
    assert_eq!(change_ghost_default(true, Some(ChatMode::Ghost), false, false),
        DefaultChange { keep_on: false, replace_current_with: None });
    assert_eq!(retire_context(ChatMode::Ghost), ContextRetirement::DiscardPrivate);
    assert!(no_learning(ChatMode::Ghost, false));
}

#[test]
fn new_chat_and_restart_keep_only_default_mode_never_private_context() {
    for (saved, next) in [(None, ChatMode::Ordinary), (Some(false), ChatMode::Ordinary), (Some(true), ChatMode::Ghost)] {
        assert_eq!(new_chat(ChatMode::Ghost, saved, true),
            Some(NewChatPlan { next, retirement: ContextRetirement::DiscardPrivate }));
        assert_eq!(fresh_chat_mode(saved), next);
    }
}

#[test]
fn ordinary_pending_files_block_new_chat_but_history_and_no_learning_are_independent() {
    assert_eq!(new_chat(ChatMode::Ordinary, Some(true), true), None);
    assert_eq!(new_chat(ChatMode::Ordinary, Some(false), false),
        Some(NewChatPlan { next: ChatMode::Ordinary, retirement: ContextRetirement::PreserveOrdinaryHistory }));
    assert!(!no_learning(ChatMode::Ordinary, false));
    assert!(no_learning(ChatMode::Ordinary, true));
}

#[test]
fn cookie_acceptance_defaults_off_and_third_party_is_always_refused() {
    for (saved, expected) in [(None, false), (Some(false), false), (Some(true), true)] {
        assert_eq!(CookieAcceptance::from_saved(saved), CookieAcceptance { first_party: expected, third_party: false });
    }
}

#[test]
fn closing_chat_retains_ordinary_jar_but_ghost_profile_is_never_reused() {
    assert_eq!(close_profile(ChatMode::Ordinary), ProfileClose::PreserveChatProfileBlockBackground);
    assert_eq!(close_profile(ChatMode::Ghost), ProfileClose::DiscardGhostProfileNeverReuse);
}

#[test]
fn ghost_search_uses_only_enabled_brave_and_duckduckgo_in_exact_order() {
    let mut turn = GhostSearchTurn::default();
    let both = turn.authorize(request("Question", "settings"), Consent::Approved, checkpoint("settings")).unwrap();
    assert_eq!(both.sources(), &[SearchSource::Brave, SearchSource::DuckDuckGo]);
    let duck = GhostSearchRequest::prepare("Question", "settings", false, true, true, Some(SearchSource::DuckDuckGo)).unwrap();
    assert_eq!(turn.authorize(duck, Consent::Approved, checkpoint("settings")).unwrap().sources(), &[SearchSource::DuckDuckGo]);
    assert!(matches!(GhostSearchRequest::prepare("Question", "settings", false, false, false, None), Err(SearchError::NoSources)));
    assert!(matches!(GhostSearchRequest::prepare("Question", "settings", false, false, true, Some(SearchSource::Brave)), Err(SearchError::NoSources)));
}

#[test]
fn unsupported_sources_and_local_only_fail_before_consent() {
    for source in [SearchSource::Google, SearchSource::Searxng] {
        assert!(!ghost_allows_source(source));
        assert!(matches!(GhostSearchRequest::prepare("Question", "settings", false, true, true, Some(source)), Err(SearchError::UnsupportedSource)));
    }
    assert!(matches!(GhostSearchRequest::prepare("Question", "settings", true, true, true, None), Err(SearchError::LocalOnly)));
}

#[test]
fn search_query_uses_kotlin_utf16_bound_and_refuses_iso_controls() {
    assert!(GhostSearchRequest::prepare(&"a".repeat(1024), "s", false, true, true, None).is_ok());
    assert!(matches!(GhostSearchRequest::prepare(&"a".repeat(1025), "s", false, true, true, None), Err(SearchError::InvalidQuery)));
    assert!(GhostSearchRequest::prepare(&"😀".repeat(512), "s", false, true, true, None).is_ok());
    assert!(matches!(GhostSearchRequest::prepare(&"😀".repeat(513), "s", false, true, true, None), Err(SearchError::InvalidQuery)));
    for control in (0_u32..=31).chain(127..=159) {
        let query = format!("Question{}", char::from_u32(control).unwrap());
        assert!(matches!(GhostSearchRequest::prepare(&query, "s", false, true, true, None), Err(SearchError::InvalidQuery)));
    }
    for blank in ["", " ", "\u{a0}\u{2007}\u{202f}", "\u{2028}"] {
        assert!(matches!(GhostSearchRequest::prepare(blank, "s", false, true, true, None), Err(SearchError::InvalidQuery)));
    }
    assert!(GhostSearchRequest::prepare("a\u{2028}b", "s", false, true, true, None).is_ok());
}

#[test]
fn consent_is_exact_query_plan_and_settings_within_one_turn() {
    let mut turn = GhostSearchTurn::default();
    let original = request("Question", "first");
    assert_eq!(turn.authorize(original, Consent::NotAsked, checkpoint("first")), Err(SearchError::NeedsConsent));
    assert!(turn.authorize(original, Consent::Approved, checkpoint("first")).is_ok());
    assert!(!turn.requires_consent(&original));
    assert!(turn.authorize(original, Consent::NotAsked, checkpoint("first")).is_ok());
    let changed_plan = GhostSearchRequest::prepare("Question", "first", false, true, true, Some(SearchSource::Brave)).unwrap();
    for different in [request("Question ", "first"), request("question", "first"), request("Question", "second"), changed_plan] {
        assert!(turn.requires_consent(&different));
    }
}

#[test]
fn a_new_turn_never_inherits_saved_or_previous_approval() {
    let r = request("Question", "s");
    let mut first = GhostSearchTurn::default();
    first.authorize(r, Consent::Approved, checkpoint("s")).unwrap();
    let mut second = GhostSearchTurn::default();
    assert_eq!(second.authorize(r, Consent::NotAsked, checkpoint("s")), Err(SearchError::NeedsConsent));
}

#[test]
fn declined_or_missing_consent_cannot_record_approval() {
    let r = request("Question", "s");
    let mut turn = GhostSearchTurn::default();
    assert_eq!(turn.authorize(r, Consent::Denied, checkpoint("s")), Err(SearchError::Denied));
    assert!(turn.requires_consent(&r));
    assert!(!turn.approved_plan_is_current(&r, checkpoint("s")));
}

#[test]
fn settings_change_during_warning_or_retrieval_revokes_the_exact_plan() {
    let r = request("Question", "before");
    let mut turn = GhostSearchTurn::default();
    assert_eq!(turn.authorize(r, Consent::Approved, checkpoint("after")), Err(SearchError::SettingsChanged));
    assert!(turn.requires_consent(&r));
    turn.authorize(r, Consent::Approved, checkpoint("before")).unwrap();
    assert!(!turn.approved_plan_is_current(&r, checkpoint("after")));
    assert!(!turn.approved_plan_is_current(&r, SearchCheckpoint { owner_active: true, local_only: true, fingerprint: "before" }));
    let changed = request("Question", "after");
    assert_eq!(turn.authorize(changed, Consent::NotAsked, checkpoint("after")), Err(SearchError::NeedsConsent));
}

#[test]
fn retired_owner_or_cancel_during_warning_cannot_accept_late_consent() {
    let r = request("Question", "s");
    let mut turn = GhostSearchTurn::default();
    assert_eq!(turn.authorize(r, Consent::Approved, SearchCheckpoint { owner_active: false, local_only: false, fingerprint: "s" }), Err(SearchError::Retired));
    assert!(turn.requires_consent(&r));
    turn.authorize(r, Consent::Approved, checkpoint("s")).unwrap();
    turn.retire(); turn.retire();
    assert!(!turn.approved_plan_is_current(&r, checkpoint("s")));
    assert_eq!(turn.authorize(r, Consent::Approved, checkpoint("s")), Err(SearchError::Retired));
}

#[test]
fn ghost_disables_provider_owned_search_without_changing_ordinary_choice() {
    for requested in [false, true] {
        assert!(!provider_web_search(requested, ChatMode::Ghost));
        assert_eq!(provider_web_search(requested, ChatMode::Ordinary), requested);
    }
}

#[test]
fn ghost_no_photo_request_selects_description_without_photo_consent() {
    let mut request = GhostMediaRequest::default();
    assert_eq!(request.resolve(false, None, true), Ok(OnlineMediaMode::LocalDescription));
    assert_eq!(request.resolve(true, None, true), Err(MediaError::Denied));
}

#[test]
fn saved_erase_choice_or_missing_warning_cannot_authorize_ghost_originals() {
    let mut request = GhostMediaRequest::default();
    for mode in [None, Some(OnlineMediaMode::EraseMetadata)] {
        assert_eq!(request.resolve(true, mode, true), Err(MediaError::Denied));
    }
    assert_eq!(request.resolve(true, Some(OnlineMediaMode::LocalDescription), true), Ok(OnlineMediaMode::LocalDescription));
    assert_eq!(request.resolve(true, None, true), Ok(OnlineMediaMode::LocalDescription));
    assert_eq!(GhostMediaRequest::default().resolve(true, None, true), Err(MediaError::Denied));
}

#[test]
fn canceled_photo_approval_is_not_cached_for_a_later_attempt() {
    let mut request = GhostMediaRequest::default();
    assert_eq!(request.resolve(true, Some(OnlineMediaMode::LocalDescription), false), Err(MediaError::Retired));
    assert_eq!(request.resolve(true, None, true), Err(MediaError::Denied));
}

#[test]
fn prepared_description_must_be_current_and_contain_no_original_attachments() {
    assert_eq!(validate_ghost_description(true, false), Ok(()));
    assert_eq!(validate_ghost_description(true, true), Err(MediaError::OriginalAttachmentsRemain));
    assert_eq!(validate_ghost_description(false, false), Err(MediaError::Retired));
    assert_eq!(validate_ghost_description(false, true), Err(MediaError::Retired));
}
