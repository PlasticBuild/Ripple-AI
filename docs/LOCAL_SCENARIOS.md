# Local scenario analysis

Scenario analysis is an optional Ripple-native local tool, disabled by default. Enable it under Tools in AI chat, choose a usable Local AI assistant, and send `Explore scenario: <question>`. Optional reference text follows a newline-delimited `Sources:` heading; current-turn text attachments are also supported. Images are read through local OCR. No online helper or external verification is used.

Default mode performs three sequential completions using one admitted model. Thorough mode performs seven and can take longer. The whole operation has a cooperative 90-second deadline and uses the normal Stop, chat/workspace ownership and model-admission rules. If the deadline or retirement fails, the operation fails rather than publishing a partial forecast. Performance and factual quality depend on the chosen device/model; the perspectives are not independent votes.

The report labels hypothetical claims, uncertain assumptions, submitted source coverage and any abridged reference excerpts. It is not a verified forecast. Scenario reports remain original chat messages but are excluded from personal-memory learning and compacted factual summaries. Ghost keeps its existing private no-save behavior.

This independently authored GPL-3.0-or-later code uses no MiroFish, OASIS or Zep source/service. The original Build58 handoff ZIP was 73,769 bytes, SHA256 `2ef6954d5032e179b252d0b1495376d72dec86310ae9e2b5025d6b3dd8e17ebd`. The bounded `rust/ripple-scenarios` crate owns no inference, files or network. Its checked UTF-16 adapter and six JNI methods are part of the existing full `libripple_core.so`; the separate Rust inference bridge is unchanged.

Rebuild with the existing `scripts/build-rust-core.ps1 -WithTests` using explicit toolchain/cache paths, then run the native bridge verifier for both ABIs and actual model/Stop/joined-retirement acceptance. Isolated source or component compilation does not qualify a packaged release.
