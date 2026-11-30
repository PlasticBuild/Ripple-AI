//! Closed routing decisions cannot carry rewritten prompts or executable actions.

pub const MAX_OUTPUT_TOKENS: u32 = 32;
pub const COOPERATIVE_DEADLINE_MILLIS: u64 = 12_000;
pub const MAX_INPUT_UTF8_BYTES: usize = 4096;
pub const MAX_REPLY_UTF16_UNITS: usize = 96;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Tier { Simple, Complex }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AppContext { None, Documents, Objects, Voice, All }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Decision { pub tier: Tier, pub context: AppContext }

impl Decision {
    pub fn decode(raw: &str) -> Option<Self> {
        if raw.encode_utf16().take(MAX_REPLY_UTF16_UNITS + 1).count() > MAX_REPLY_UTF16_UNITS { return None; }
        let (tier, context) = trim_kotlin(raw).split_once('|')?;
        Some(Self {
            tier: match tier { "SIMPLE" => Tier::Simple, "COMPLEX" => Tier::Complex, _ => return None },
            context: match context {
                "NONE" => AppContext::None, "DOCUMENTS" => AppContext::Documents,
                "OBJECTS" => AppContext::Objects, "VOICE" => AppContext::Voice,
                "ALL" => AppContext::All, _ => return None,
            },
        })
    }
}

// Kotlin/JVM Char.isWhitespace includes separator controls U+001C..1F but not U+0085.
fn kotlin_whitespace(c: char) -> bool {
    (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
}

fn trim_kotlin(text: &str) -> &str { text.trim_matches(kotlin_whitespace) }

pub fn acceptable_question(text: &str) -> bool {
    text.len() <= MAX_INPUT_UTF8_BYTES && !trim_kotlin(text).is_empty() &&
        text.encode_utf16().take(MAX_INPUT_UTF8_BYTES + 1).count() <= MAX_INPUT_UTF8_BYTES &&
        !text.chars().any(|c| iso_control(c) && !matches!(c, '\n' | '\r' | '\t'))
}

pub(crate) fn iso_control(c: char) -> bool {
    c <= '\u{1f}' || ('\u{7f}'..='\u{9f}').contains(&c)
}

/// Only standalone exact greetings and tiny integer arithmetic skip classification.
pub fn deterministic(question: &str, has_history: bool) -> Option<Decision> {
    if has_history || !acceptable_question(question) { return None; }
    let text = trim_kotlin(question);
    let greeting = text.trim_end_matches(['.', '!', '?']);
    if ["hi", "hello", "hey", "thanks", "thank you", "good morning", "good evening"].iter()
        .any(|known| greeting.chars().flat_map(char::to_lowercase).eq(known.chars())) || tiny_arithmetic(text) {
        Some(Decision { tier: Tier::Simple, context: AppContext::None })
    } else { None }
}

fn regex_space(b: u8) -> bool { matches!(b, b' ' | b'\t' | b'\n' | 0x0b | 0x0c | b'\r') }

fn skip_space(bytes: &[u8], position: &mut usize) {
    while bytes.get(*position).is_some_and(|b| regex_space(*b)) { *position += 1; }
}

fn digits(bytes: &[u8], position: &mut usize) -> bool {
    let start = *position;
    while bytes.get(*position).is_some_and(u8::is_ascii_digit) { *position += 1; }
    (1..=3).contains(&(*position - start))
}

fn tiny_arithmetic(mut text: &str) -> bool {
    if text.get(..7).is_some_and(|prefix| prefix.eq_ignore_ascii_case("what is")) {
        let rest = &text[7..];
        if !rest.as_bytes().first().is_some_and(|b| regex_space(*b)) { return false; }
        text = rest.trim_start_matches(|c: char| c.is_ascii() && regex_space(c as u8));
    }
    let bytes = text.as_bytes();
    let mut p = 0;
    if !digits(bytes, &mut p) { return false; }
    skip_space(bytes, &mut p);
    if !bytes.get(p).is_some_and(|b| matches!(b, b'+' | b'*' | b'-')) { return false; }
    p += 1;
    skip_space(bytes, &mut p);
    if !digits(bytes, &mut p) { return false; }
    skip_space(bytes, &mut p);
    if bytes.get(p).is_some_and(|b| matches!(b, b'=' | b'?')) { p += 1; }
    p == bytes.len()
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ModelMode { Automatic, Fusion, Manual, Imported, Online }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RequestRole { PrimaryAnswer, FinalAnswer, Helper, InternalDecision, Preload }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct RequestScope {
    pub mode: ModelMode,
    pub role: RequestRole,
    pub enabled: bool,
    /// The caller has deferred only the main-home chat's app-owned tool inventory.
    pub deferred_main_chat: bool,
    pub has_latest_user: bool,
    pub visual: bool,
    pub has_attachments: bool,
    pub selected_reference: bool,
}

impl RequestScope {
    pub fn tasking_eligible(self) -> bool {
        // The Android owner sets enabled for Fusion only after its explicit Bonsai
        // coordinator opt-in. The mode alone never admits or downloads a model.
        matches!(self.mode, ModelMode::Automatic | ModelMode::Fusion) &&
            self.role == RequestRole::PrimaryAnswer && self.enabled &&
            self.deferred_main_chat && self.has_latest_user &&
            !self.visual && !self.has_attachments && !self.selected_reference
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AnswerRoute { Ordinary, InstalledFast }

/// Installed/admitted are facts supplied by the runtime owner; this function never downloads.
pub fn answer_route(scope: RequestScope, hint: Option<Decision>, installed: bool, admitted: bool) -> AnswerRoute {
    if scope.tasking_eligible() && installed && admitted && hint.is_some_and(|d| d.tier == Tier::Simple) {
        AnswerRoute::InstalledFast
    } else { AnswerRoute::Ordinary }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CapabilitySelection { pub invariant_core: bool, pub documents: bool, pub objects: bool, pub voice: bool }

/// Prompt context selection is separate from every tool's permission/consent authority.
pub fn capabilities(hint: Option<Decision>) -> CapabilitySelection {
    let context = hint.map_or(AppContext::None, |d| d.context);
    CapabilitySelection {
        invariant_core: true,
        documents: matches!(context, AppContext::Documents | AppContext::All),
        objects: matches!(context, AppContext::Objects | AppContext::All),
        voice: matches!(context, AppContext::Voice | AppContext::All),
    }
}
