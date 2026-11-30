use std::{io::Read, path::{Path, PathBuf}};
use sha2::{Digest, Sha256};
use crate::{EngineFailure, FailureKind, LoadSpec};

pub(crate) struct LocalAssets {
    pub model: PathBuf,
    pub projector: PathBuf,
    pub directory: PathBuf,
}

impl LocalAssets {
    /// Give the offline upstream API an explicit path instead of consulting HOME.
    /// Cache::new stores this path; local-only loading does not create it. Keep
    /// the token-file location inside this unused child, away from asset files.
    pub(crate) fn hf_cache_directory(&self) -> PathBuf {
        self.directory.join(".ripple-hf-cache").join("hub")
    }
}

const ROCKET_TOKENIZER_BYTES: u64 = 1_363_063;
const ROCKET_TOKENIZER_SHA256: &str = "89b3acb9dad55b2b647ad874bf09caa30ce15639cb7f9326f49788100bff66cb";

fn rocket_tokenizer(directory: &Path) -> Result<(), EngineFailure> {
    if !directory.is_dir() {
        return Err(EngineFailure::validation("Rocket metadata directory invalid"));
    }
    let tokenizer = local_regular(&directory.join("tokenizer.json"), "json", ROCKET_TOKENIZER_BYTES)?;
    if tokenizer.parent() != Some(directory) {
        return Err(EngineFailure::validation("Rocket tokenizer must stay in its metadata directory"));
    }
    let mut bytes = Vec::new();
    std::fs::File::open(tokenizer).and_then(|file| file.take(ROCKET_TOKENIZER_BYTES + 1).read_to_end(&mut bytes))
        .map_err(|_| EngineFailure::validation("Rocket tokenizer could not be read"))?;
    let actual = format!("{:x}", Sha256::digest(&bytes));
    if bytes.len() as u64 != ROCKET_TOKENIZER_BYTES || actual != ROCKET_TOKENIZER_SHA256 {
        return Err(EngineFailure::validation("Rocket tokenizer does not match its pinned derived metadata"));
    }
    Ok(())
}

fn local_regular(path: &Path, extension: &str, maximum: u64) -> Result<PathBuf, EngineFailure> {
    let metadata = std::fs::symlink_metadata(path)
        .map_err(|e| EngineFailure::idle(FailureKind::Load, e.to_string()))?;
    if !metadata.is_file() || metadata.file_type().is_symlink() || metadata.len() == 0
        || metadata.len() > maximum || path.extension().and_then(|s| s.to_str()) != Some(extension) {
        return Err(EngineFailure::validation("model assets must be bounded nonempty local regular files"));
    }
    path.canonicalize().map_err(|e| EngineFailure::idle(FailureKind::Load, e.to_string()))
}

// Complete all local-file admission before constructing any upstream loader/API.
pub(crate) fn admit(spec: &LoadSpec) -> Result<LocalAssets, EngineFailure> {
    let model = local_regular(&spec.model, "gguf", 20 * 1024 * 1024 * 1024)?;
    if !spec.profile.supports_images() {
        if !spec.projector.as_os_str().is_empty() { return Err(EngineFailure::validation("text-only model must not have a projector")); }
        let directory = spec.original_assets.canonicalize()
            .map_err(|e| EngineFailure::idle(FailureKind::Load, e.to_string()))?;
        if directory.to_str().is_none() {
            return Err(EngineFailure::validation("non-UTF8 text metadata path"));
        }
        if spec.profile == crate::ModelProfile::Rocket {
            // Kotlin prepares only the pinned public asset inside noBackupFilesDir;
            // the worker separately enforces all paths remain within app-owned roots.
            rocket_tokenizer(&directory)?;
        } else if let Some(bytes) = crate::pinned_text_assets::weight_bytes(spec.profile) {
            if std::fs::metadata(&model).map_err(|_| EngineFailure::validation("text weight size unavailable"))?.len() != bytes {
                return Err(EngineFailure::validation("text weight size does not match selected managed pack"));
            }
            crate::pinned_text_assets::validate(spec.profile, &directory)?;
        } else if Some(directory.as_path()) != model.parent() {
            return Err(EngineFailure::validation("text-only assets must be the verified model directory"));
        }
        return Ok(LocalAssets { model, projector: PathBuf::new(), directory });
    }
    let projector = local_regular(&spec.projector, "gguf", 4 * 1024 * 1024 * 1024)?;
    let config = local_regular(&spec.original_assets.join("config.json"), "json", 1024 * 1024)?;
    let processor = if matches!(spec.profile.architecture(), "lfm2" | "lfm3") { "processor_config.json" }
        else { "preprocessor_config.json" };
    local_regular(&spec.original_assets.join(processor), "json", 1024 * 1024)?;
    let directory = config.parent().ok_or_else(|| EngineFailure::validation("invalid config directory"))?.to_owned();
    if projector.parent() != model.parent() {
        return Err(EngineFailure::validation("model and projector must share one verified local directory"));
    }
    for path in [&model, &projector, &directory] {
        if path.to_str().is_none() { return Err(EngineFailure::validation("non-UTF8 model path")); }
    }
    Ok(LocalAssets { model, projector, directory })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ModelProfile;
    use std::sync::atomic::{AtomicU64, Ordering};
    struct Fixture(PathBuf);
    impl Fixture {
        fn new() -> Self {
            static SEQUENCE: AtomicU64 = AtomicU64::new(0);
            let path = std::env::temp_dir().join(format!("ripple-provider-assets-{}-{}", std::process::id(), SEQUENCE.fetch_add(1, Ordering::Relaxed)));
            std::fs::create_dir(&path).unwrap();
            Self(path)
        }
        fn file(&self, name: &str) -> PathBuf {
            let path = self.0.join(name);
            std::fs::write(&path, b"{}\n").unwrap();
            path
        }
    }
    impl Drop for Fixture { fn drop(&mut self) { std::fs::remove_dir_all(&self.0).unwrap(); } }

    #[test]
    fn missing_config_stops_before_local_loader_admission() {
        let fixture = Fixture::new();
        let spec = LoadSpec { profile: ModelProfile::Fast, model: fixture.file("model.gguf"),
            projector: fixture.file("projector.gguf"), original_assets: fixture.0.clone() };
        let error = admit(&spec).err().unwrap();
        assert_eq!(error.kind, FailureKind::Load);
        assert!(error.runtime_retired);
        fixture.file("config.json");
        assert!(admit(&spec).is_err());
        fixture.file("processor_config.json");
        assert!(admit(&spec).is_ok());
    }

    #[test]
    fn qwen_requires_its_actual_patch_processor_and_local_paths() {
        let fixture = Fixture::new();
        let mut spec = LoadSpec { profile: ModelProfile::Balanced, model: fixture.file("model.gguf"),
            projector: fixture.file("projector.gguf"), original_assets: fixture.0.clone() };
        fixture.file("config.json");
        fixture.file("processor_config.json");
        assert!(admit(&spec).is_err());
        fixture.file("preprocessor_config.json");
        assert!(admit(&spec).is_ok());
        spec.model = PathBuf::from("Qwen/remote-model.gguf");
        assert!(admit(&spec).is_err());
    }

    #[test]
    fn offline_cache_path_uses_admitted_canonical_assets_without_creating_entries() {
        let fixture = Fixture::new();
        let spec = LoadSpec { profile: ModelProfile::Fast, model: fixture.file("model.gguf"),
            projector: fixture.file("projector.gguf"), original_assets: fixture.0.join(".") };
        fixture.file("config.json");
        fixture.file("processor_config.json");
        fixture.file("LICENSE");
        let entries = || {
            let mut names = std::fs::read_dir(&fixture.0).unwrap()
                .map(|entry| entry.unwrap().file_name()).collect::<Vec<_>>();
            names.sort();
            names
        };
        let before = entries();
        let admitted = admit(&spec).unwrap();
        let cache = admitted.hf_cache_directory();
        assert_eq!(cache, fixture.0.canonicalize().unwrap().join(".ripple-hf-cache").join("hub"));
        assert!(cache.is_absolute());
        assert!(!cache.exists());
        assert_eq!(entries(), before);
        assert_eq!(before.len(), 5);
    }

    #[test]
    fn rejected_local_assets_do_not_create_an_offline_cache() {
        let fixture = Fixture::new();
        let spec = LoadSpec { profile: ModelProfile::Fast, model: fixture.file("model.gguf"),
            projector: fixture.file("projector.gguf"), original_assets: fixture.0.clone() };
        fixture.file("config.json");
        assert!(admit(&spec).is_err());
        assert!(!fixture.0.join(".ripple-hf-cache").exists());
        assert_eq!(std::fs::read_dir(&fixture.0).unwrap().count(), 3);
    }
    #[test]
    fn text_only_admission_requires_empty_projector_and_same_canonical_directory() {
        let fixture = Fixture::new();
        let mut spec = LoadSpec { profile: ModelProfile::Qwen35Text, model: fixture.file("model.gguf"),
            projector: PathBuf::new(), original_assets: fixture.0.clone() };
        let admitted = admit(&spec).unwrap();
        assert!(admitted.projector.as_os_str().is_empty());
        assert_eq!(std::fs::read_dir(&fixture.0).unwrap().count(), 1);
        spec.projector = fixture.file("projector.gguf");
        assert!(admit(&spec).is_err());
        spec.projector = PathBuf::new(); spec.original_assets = std::env::temp_dir();
        assert!(admit(&spec).is_err());
    }

    #[test]
    fn rocket_exact_derived_tokenizer_is_admitted_in_separate_local_metadata() {
        let fixture = Fixture::new();
        let model = fixture.file("rocket.gguf");
        let directory = fixture.0.join("metadata");
        std::fs::create_dir(&directory).unwrap();
        std::fs::write(directory.join("tokenizer.json"), include_bytes!("../test-fixtures/rocket-tokenizer.json")).unwrap();
        let mut spec = LoadSpec { profile: ModelProfile::Rocket, model, projector: PathBuf::new(), original_assets: directory.clone() };
        let admitted = admit(&spec).unwrap();
        assert_eq!(admitted.directory, directory.canonicalize().unwrap());
        assert!(admitted.projector.as_os_str().is_empty());
        assert_eq!(std::fs::read_dir(&directory).unwrap().count(), 1);
        assert!(!admitted.hf_cache_directory().exists());
        spec.profile = ModelProfile::Qwen35Text;
        assert!(admit(&spec).is_err());
    }

    #[test]
    fn rocket_missing_truncated_oversized_or_same_length_corrupt_metadata_is_refused() {
        let fixture = Fixture::new();
        let directory = fixture.0.join("metadata");
        std::fs::create_dir(&directory).unwrap();
        let spec = LoadSpec { profile: ModelProfile::Rocket, model: fixture.file("rocket.gguf"),
            projector: PathBuf::new(), original_assets: directory.clone() };
        let path = directory.join("tokenizer.json");
        assert!(admit(&spec).is_err());
        let pinned = include_bytes!("../test-fixtures/rocket-tokenizer.json");
        std::fs::write(&path, &pinned[..100]).unwrap();
        assert!(admit(&spec).is_err());
        let mut wrong = pinned.to_vec(); wrong[50] ^= 1;
        std::fs::write(&path, &wrong).unwrap();
        assert!(admit(&spec).is_err());
        wrong.push(0); std::fs::write(&path, &wrong).unwrap();
        assert!(admit(&spec).is_err());
        std::fs::remove_file(&path).unwrap(); std::fs::create_dir(&path).unwrap();
        assert!(admit(&spec).is_err());
    }

}
