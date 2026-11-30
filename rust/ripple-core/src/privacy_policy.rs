//! Pure Build55 privacy decisions. Returned plans do not perform Android cleanup or authorize I/O.

use crate::routing::iso_control;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ChatMode { Ordinary, Ghost }

pub const DEFAULT_KEEP_GHOST_ON: bool = false;
pub const DEFAULT_FIRST_PARTY_COOKIES: bool = false;

pub fn fresh_chat_mode(saved_keep_on: Option<bool>) -> ChatMode {
    if saved_keep_on.unwrap_or(DEFAULT_KEEP_GHOST_ON) { ChatMode::Ghost } else { ChatMode::Ordinary }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DefaultChange {
    pub keep_on: bool,
    /// A replacement means a fresh owner; current content must never migrate automatically.
    pub replace_current_with: Option<ChatMode>,
}

/// The Android caller supplies its existing attachment/picker/transition guard as `can_replace`.
pub fn change_ghost_default(saved_keep_on: bool, current: Option<ChatMode>, enabled: bool,
    can_replace: bool) -> DefaultChange {
    if enabled && current == Some(ChatMode::Ordinary) {
        if !can_replace { return DefaultChange { keep_on: saved_keep_on, replace_current_with: None }; }
        return DefaultChange { keep_on: true, replace_current_with: Some(ChatMode::Ghost) };
    }
    // Turning the default off never changes the current Ghost owner.
    DefaultChange { keep_on: enabled, replace_current_with: None }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ContextRetirement { DiscardPrivate, PreserveOrdinaryHistory }

pub fn retire_context(mode: ChatMode) -> ContextRetirement {
    match mode { ChatMode::Ghost => ContextRetirement::DiscardPrivate, ChatMode::Ordinary => ContextRetirement::PreserveOrdinaryHistory }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct NewChatPlan { pub next: ChatMode, pub retirement: ContextRetirement }

/// New chat discards Ghost content even with pending files; ordinary pending files block it.
pub fn new_chat(current: ChatMode, saved_keep_on: Option<bool>, has_pending_attachments: bool) -> Option<NewChatPlan> {
    if current == ChatMode::Ordinary && has_pending_attachments { return None; }
    Some(NewChatPlan { next: fresh_chat_mode(saved_keep_on), retirement: retire_context(current) })
}

pub fn no_learning(mode: ChatMode, requested: bool) -> bool { mode == ChatMode::Ghost || requested }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CookieAcceptance { pub first_party: bool, pub third_party: bool }

impl CookieAcceptance {
    /// Acceptance is independent of Ghost mode. Rejecting new cookies does not erase an old jar.
    pub fn from_saved(saved_first_party: Option<bool>) -> Self {
        Self { first_party: saved_first_party.unwrap_or(DEFAULT_FIRST_PARTY_COOKIES), third_party: false }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ProfileClose { PreserveChatProfileBlockBackground, DiscardGhostProfileNeverReuse }

pub fn close_profile(mode: ChatMode) -> ProfileClose {
    match mode {
        ChatMode::Ordinary => ProfileClose::PreserveChatProfileBlockBackground,
        ChatMode::Ghost => ProfileClose::DiscardGhostProfileNeverReuse,
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SearchSource { Brave, DuckDuckGo, Google, Searxng }

pub fn ghost_allows_source(source: SearchSource) -> bool {
    matches!(source, SearchSource::Brave | SearchSource::DuckDuckGo)
}

pub fn provider_web_search(requested: bool, mode: ChatMode) -> bool { requested && mode != ChatMode::Ghost }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SearchError { InvalidQuery, LocalOnly, UnsupportedSource, NoSources, NeedsConsent, Denied, Retired, SettingsChanged }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct GhostSearchPlan { sources: [SearchSource; 2], len: usize }

impl GhostSearchPlan {
    pub fn sources(&self) -> &[SearchSource] { &self.sources[..self.len] }
    fn selected(brave: bool, duckduckgo: bool, preferred: Option<SearchSource>) -> Result<Self, SearchError> {
        let mut plan = Self { sources: [SearchSource::Brave, SearchSource::DuckDuckGo], len: 0 };
        if let Some(source) = preferred {
            if !ghost_allows_source(source) { return Err(SearchError::UnsupportedSource); }
            if !match source { SearchSource::Brave => brave, SearchSource::DuckDuckGo => duckduckgo, _ => false } {
                return Err(SearchError::NoSources);
            }
            plan.sources[0] = source; plan.len = 1;
        } else {
            if brave { plan.sources[plan.len] = SearchSource::Brave; plan.len += 1; }
            if duckduckgo { plan.sources[plan.len] = SearchSource::DuckDuckGo; plan.len += 1; }
        }
        if plan.len == 0 { Err(SearchError::NoSources) } else { Ok(plan) }
    }
}

/// Borrowed live-turn inputs: deliberately no Debug/serialization/persistence implementation.
#[derive(Clone, Copy, Eq, PartialEq)]
pub struct GhostSearchRequest<'a> { query: &'a str, plan: GhostSearchPlan, fingerprint: &'a str }

impl<'a> GhostSearchRequest<'a> {
    pub fn prepare(query: &'a str, fingerprint: &'a str, local_only: bool, brave: bool,
        duckduckgo: bool, preferred: Option<SearchSource>) -> Result<Self, SearchError> {
        // Kotlin String.length is UTF-16, not UTF-8 bytes or Unicode scalar count.
        if query.encode_utf16().take(1025).count() > 1024 || query.chars().any(iso_control) ||
            query.chars().all(char::is_whitespace) { return Err(SearchError::InvalidQuery); }
        if local_only { return Err(SearchError::LocalOnly); }
        Ok(Self { query, plan: GhostSearchPlan::selected(brave, duckduckgo, preferred)?, fingerprint })
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Consent { NotAsked, Approved, Denied }

/// Facts rechecked by the Android owner after the consent UI and at every transport checkpoint.
pub struct SearchCheckpoint<'a> { pub owner_active: bool, pub local_only: bool, pub fingerprint: &'a str }

/// Create one instance per actual turn. It owns only exact borrowed approval keys, never I/O.
/// Mutex/coroutine cancellation, settings fingerprint creation and transport rechecks remain host work.
pub struct GhostSearchTurn<'a> { active: bool, approvals: Vec<GhostSearchRequest<'a>> }

impl Default for GhostSearchTurn<'_> {
    fn default() -> Self { Self { active: true, approvals: Vec::new() } }
}

impl<'a> GhostSearchTurn<'a> {
    pub fn retire(&mut self) { self.active = false; self.approvals.clear(); }

    pub fn requires_consent(&self, request: &GhostSearchRequest<'a>) -> bool {
        !self.approvals.contains(request)
    }

    fn checkpoint(&self, request: &GhostSearchRequest<'a>, current: &SearchCheckpoint<'_>) -> Result<(), SearchError> {
        if !self.active || !current.owner_active { return Err(SearchError::Retired); }
        if current.local_only || current.fingerprint != request.fingerprint { return Err(SearchError::SettingsChanged); }
        Ok(())
    }

    /// The result is an approved-plan decision, not a portable capability or a network dispatch.
    pub fn authorize(&mut self, request: GhostSearchRequest<'a>, consent: Consent,
        current: SearchCheckpoint<'_>) -> Result<GhostSearchPlan, SearchError> {
        if !self.active || !current.owner_active { return Err(SearchError::Retired); }
        if self.requires_consent(&request) {
            match consent {
                Consent::NotAsked => return Err(SearchError::NeedsConsent),
                Consent::Denied => return Err(SearchError::Denied),
                Consent::Approved => {},
            }
            self.checkpoint(&request, &current)?;
            self.approvals.push(request);
        } else { self.checkpoint(&request, &current)?; }
        Ok(request.plan)
    }

    pub fn approved_plan_is_current(&self, request: &GhostSearchRequest<'a>, current: SearchCheckpoint<'_>) -> bool {
        self.approvals.contains(request) && self.checkpoint(request, &current).is_ok()
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OnlineMediaMode { EraseMetadata, LocalDescription }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MediaError { Denied, Retired, OriginalAttachmentsRemain }

/// One Ghost request shares its description consent across primary/helper/final preparation.
#[derive(Default)]
pub struct GhostMediaRequest { photos_approved: bool }

impl GhostMediaRequest {
    pub fn resolve(&mut self, photos: bool, approved_mode: Option<OnlineMediaMode>,
        owner_active_after_approval: bool) -> Result<OnlineMediaMode, MediaError> {
        if photos && !self.photos_approved {
            if approved_mode != Some(OnlineMediaMode::LocalDescription) { return Err(MediaError::Denied); }
            if !owner_active_after_approval { return Err(MediaError::Retired); }
            self.photos_approved = true;
        }
        Ok(OnlineMediaMode::LocalDescription)
    }
}

/// Evaluate the prepared outbound copy, not the original local photos/attachments.
pub fn validate_ghost_description(owner_active: bool, originals_remaining: bool) -> Result<(), MediaError> {
    if !owner_active { Err(MediaError::Retired) }
    else if originals_remaining { Err(MediaError::OriginalAttachmentsRemain) }
    else { Ok(()) }
}
