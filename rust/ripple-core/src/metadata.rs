//! Exact model identity only; paths, prompts and inference outputs never enter this type.

use crate::routing::iso_control;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ExecutionPhase { Routing, Answer }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct ModelExecution<'a> {
    pub phase: ExecutionPhase,
    pub name: &'a str,
    pub variant: &'a str,
    pub revision: &'a str,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum MetadataError { InvalidName, InvalidVariant, InvalidRevision }

impl<'a> ModelExecution<'a> {
    pub fn validate(self) -> Result<Self, MetadataError> {
        if !valid_label(self.name) { return Err(MetadataError::InvalidName); }
        if !valid_label(self.variant) { return Err(MetadataError::InvalidVariant); }
        if !matches!(self.revision.len(), 40 | 64) ||
            !self.revision.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
            return Err(MetadataError::InvalidRevision);
        }
        Ok(self)
    }
}

fn valid_label(label: &str) -> bool {
    label.encode_utf16().take(161).count() <= 160 && !label.trim().is_empty() &&
        !label.chars().any(iso_control) && !label.contains(['/', '\\']) && !label.contains("://")
}

/// Build55 catalog parity fixture; model weights/projector remain separately licensed and absent here.
pub const FAST_MODEL_NAME: &str = "LFM2.5-VL-450M";
pub const FAST_MODEL_VARIANT: &str = "LFM2.5-VL-450M-Q8_0.gguf";
pub const FAST_MODEL_REVISION: &str = "1abed04b6fe71314d8c446a1371c03d7c332266d";

pub fn catalog_fast(phase: ExecutionPhase) -> ModelExecution<'static> {
    ModelExecution { phase, name: FAST_MODEL_NAME, variant: FAST_MODEL_VARIANT, revision: FAST_MODEL_REVISION }
}
