//! Exact small public sidecars for three selected manual text checkpoints.
//! Full GGUF SHA is verified by managed downloads; this independently binds
//! native loading to the correct size and immutable metadata bundle.
use crate::{EngineFailure, ModelProfile};
use sha2::{Digest, Sha256};
use std::{io::Read, path::Path};

type Entry = (&'static str, u64, &'static str);
fn bundle(profile: ModelProfile) -> Option<(u64, &'static [Entry])> {
    match profile {
        ModelProfile::Gemma4E2 => Some((3462680032, &[
            ("LICENSE-APACHE.txt", 11357, "c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4"),
            ("MODEL-README.md", 27955, "3e0608a6be80e3eb040a5aa6c76707809503deb85be6360184a118fb6156526c"),
            ("chat_template.jinja", 18569, "0a2c8073c878ab1da004bee933a998606537bbb62016310352c7285c3f01c5b5"),
            ("config.json", 4954, "1b28f3d2c3100f6c594754b81107428bd7b822a7f48272ca681dae9d2ec38330"),
            ("provenance.json", 1201, "7249744f90d0a918cd1bfe7356c46a2dc6baaf0b7afd32fd2e23f87976de5507"),
            ("tokenizer-binding.json", 1061, "0eafc53cba9319310ab37a56fd151577535357d964c42054d28471e54b772124"),
        ])),
        ModelProfile::Gemma4E4 => Some((5820883424, &[
            ("LICENSE-APACHE.txt", 11357, "c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4"),
            ("MODEL-README.md", 27956, "b21e4f69614ccd77baa2f3797d05311040dee07b989cb9f0d25111aa4b605b2c"),
            ("chat_template.jinja", 18569, "0a2c8073c878ab1da004bee933a998606537bbb62016310352c7285c3f01c5b5"),
            ("config.json", 5145, "33b10c02df3c2e8536cf323d29d53262aaa2f4d11dbe19bc729373fbe90295d4"),
            ("provenance.json", 1201, "24c1243ea6c8058b2823582e8cbb05beec8e52ef7766dffd14d27a941c246905"),
            ("tokenizer-binding.json", 1061, "dd530467d5eeb6c4d8ee39009c7ad77c09dddda9f700d390a96489ce0400ee96"),
        ])),
        ModelProfile::MiniCpm3 => Some((2469791584, &[
            ("CODE-LICENSE.txt", 11335, "202d02b14796563546e1a1d1e761410fa9e399bf7e1b85d8b43c972658341202"),
            ("MODEL-LICENSE.md", 5655, "8603ca877636626b927fbed6fef315f854f6fc78588c1ad282d57bd465fd37df"),
            ("MODEL-README.md", 8675, "d7faca2192643f3adbf0268f7e0a29725890965c47ade5cf8c4a6e41901f6d08"),
            ("chat_template.jinja", 196, "153280e3ff55d19da1398bdb3914ee2a51b80429bfaedde11d7d216c39db80f3"),
            ("config.json", 1929, "cf1d08cb7c1815c676e685bd6ce94eb8b85a57d53871e6e159ee8c650717d98a"),
            ("provenance.json", 1741, "db937f89aebd483050d546356e72b444b1cb395ac8e027ca7d74a7c58ccb68b0"),
            ("tokenizer-binding.json", 1015, "c66171e95ff1558a0a74c4714edca1cd6a8ff1127b75955d66f86d47fa411742"),
        ])),
        _ => None,
    }
}
pub(crate) fn weight_bytes(profile: ModelProfile) -> Option<u64> { bundle(profile).map(|b| b.0) }

pub(crate) fn validate(profile: ModelProfile, directory: &Path) -> Result<(), EngineFailure> {
    let (_, files) = bundle(profile).ok_or_else(|| EngineFailure::validation("text sidecar profile invalid"))?;
    let fail = || EngineFailure::validation("text sidecars do not match selected pinned metadata");
    let canonical = directory.canonicalize().map_err(|_| fail())?;
    if canonical != directory || !directory.is_dir() { return Err(fail()); }
    let mut names = std::fs::read_dir(directory).map_err(|_| fail())?
        .map(|entry| entry.map(|e| e.file_name()).map_err(|_| fail())).collect::<Result<Vec<_>, _>>()?;
    names.sort();
    let mut expected = files.iter().map(|(name, _, _)| std::ffi::OsString::from(*name)).collect::<Vec<_>>();
    expected.sort();
    if names != expected { return Err(fail()); }
    for (name, size, hash) in files {
        if *size == 0 || *size > 128 * 1024 { return Err(fail()); }
        let path = directory.join(name);
        let metadata = std::fs::symlink_metadata(&path).map_err(|_| fail())?;
        if !metadata.is_file() || metadata.file_type().is_symlink() || metadata.len() != *size
            || path.canonicalize().map_err(|_| fail())? != path { return Err(fail()); }
        let mut bytes = Vec::with_capacity(*size as usize);
        std::fs::File::open(path).and_then(|f| f.take(*size + 1).read_to_end(&mut bytes)).map_err(|_| fail())?;
        if bytes.len() as u64 != *size || format!("{:x}", Sha256::digest(&bytes)) != *hash { return Err(fail()); }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{path::PathBuf, sync::atomic::{AtomicU64, Ordering}};
    fn contents(profile: ModelProfile) -> &'static [(&'static str, &'static [u8])] {
        match profile {
            ModelProfile::Gemma4E2 => &[
                ("LICENSE-APACHE.txt", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e2b_q4/LICENSE-APACHE.txt")),
                ("MODEL-README.md", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e2b_q4/MODEL-README.md")),
                ("chat_template.jinja", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e2b_q4/chat_template.jinja")),
                ("config.json", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e2b_q4/config.json")),
                ("provenance.json", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e2b_q4/provenance.json")),
                ("tokenizer-binding.json", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e2b_q4/tokenizer-binding.json")),
            ],
            ModelProfile::Gemma4E4 => &[
                ("LICENSE-APACHE.txt", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e4b_q5/LICENSE-APACHE.txt")),
                ("MODEL-README.md", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e4b_q5/MODEL-README.md")),
                ("chat_template.jinja", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e4b_q5/chat_template.jinja")),
                ("config.json", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e4b_q5/config.json")),
                ("provenance.json", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e4b_q5/provenance.json")),
                ("tokenizer-binding.json", include_bytes!("../test-fixtures/optional-text-pinned/text_gemma4_e4b_q5/tokenizer-binding.json")),
            ],
            ModelProfile::MiniCpm3 => &[
                ("CODE-LICENSE.txt", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/CODE-LICENSE.txt")),
                ("MODEL-LICENSE.md", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/MODEL-LICENSE.md")),
                ("MODEL-README.md", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/MODEL-README.md")),
                ("chat_template.jinja", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/chat_template.jinja")),
                ("config.json", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/config.json")),
                ("provenance.json", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/provenance.json")),
                ("tokenizer-binding.json", include_bytes!("../test-fixtures/optional-text-pinned/text_minicpm3_4b_q4/tokenizer-binding.json")),
            ],
            _ => panic!("fixture profile missing"),
        }
    }
    struct Fixture(PathBuf);
    impl Fixture {
        fn new(profile: ModelProfile) -> Self {
            static SEQUENCE: AtomicU64 = AtomicU64::new(0);
            let root = std::env::temp_dir().join(format!("ripple-three-text-{}-{}", std::process::id(), SEQUENCE.fetch_add(1, Ordering::Relaxed)));
            std::fs::create_dir(&root).unwrap();
            let root = root.canonicalize().unwrap();
            for (name, bytes) in contents(profile) { std::fs::write(root.join(name), bytes).unwrap(); }
            Self(root)
        }
    }
    impl Drop for Fixture { fn drop(&mut self) { std::fs::remove_dir_all(&self.0).unwrap(); } }

    #[test]
    fn each_exact_bundle_binds_only_its_selected_profile_without_creating_cache_files() {
        for profile in [ModelProfile::Gemma4E2, ModelProfile::Gemma4E4, ModelProfile::MiniCpm3] {
            let fixture = Fixture::new(profile);
            validate(profile, &fixture.0).unwrap();
            assert_eq!(std::fs::read_dir(&fixture.0).unwrap().count(), contents(profile).len());
            for other in [ModelProfile::Gemma4E2, ModelProfile::Gemma4E4, ModelProfile::MiniCpm3] {
                if other != profile { assert!(validate(other, &fixture.0).is_err()); }
            }
        }
        assert!(weight_bytes(ModelProfile::Rocket).is_none());
        assert_eq!(weight_bytes(ModelProfile::MiniCpm3), Some(2_469_791_584));
        assert_eq!(ModelProfile::MiniCpm3.context_tokens(), 1024);
        assert_eq!(ModelProfile::Rocket.context_tokens(), 4096);
        assert!(!ModelProfile::MiniCpm3.supports_images());
    }

    #[test]
    fn missing_extra_truncated_same_length_corrupt_and_directory_sidecars_are_refused() {
        let profile = ModelProfile::MiniCpm3;
        let fixture = Fixture::new(profile);
        let path = fixture.0.join("config.json");
        let original = std::fs::read(&path).unwrap();
        std::fs::remove_file(&path).unwrap();
        assert!(validate(profile, &fixture.0).is_err());
        std::fs::write(&path, &original[..20]).unwrap();
        assert!(validate(profile, &fixture.0).is_err());
        let mut corrupt = original.clone(); corrupt[30] ^= 1;
        std::fs::write(&path, &corrupt).unwrap();
        assert!(validate(profile, &fixture.0).is_err());
        std::fs::write(&path, &original).unwrap();
        let extra = fixture.0.join("tokenizer.json"); std::fs::write(&extra, b"{}").unwrap();
        assert!(validate(profile, &fixture.0).is_err());
        std::fs::remove_file(extra).unwrap();
        std::fs::remove_file(&path).unwrap(); std::fs::create_dir(&path).unwrap();
        assert!(validate(profile, &fixture.0).is_err());
    }

    #[test]
    fn mini_original_config_license_and_embedded_tokenizer_binding_are_independently_pinned() {
        let files = bundle(ModelProfile::MiniCpm3).unwrap().1;
        assert!(files.contains(&("config.json", 1929, "cf1d08cb7c1815c676e685bd6ce94eb8b85a57d53871e6e159ee8c650717d98a")));
        assert!(files.contains(&("MODEL-LICENSE.md", 5655, "8603ca877636626b927fbed6fef315f854f6fc78588c1ad282d57bd465fd37df")));
        assert!(files.iter().any(|(name, _, _)| *name == "tokenizer-binding.json"));
        assert!(!files.iter().any(|(name, _, _)| *name == "tokenizer.json"));
    }
}
