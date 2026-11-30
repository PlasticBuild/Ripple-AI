# Build56 integrated Rust privacy policy

This dependency-free, safe Rust crate integrates the reviewed privacy staging derivative of the frozen Build56 routing/metadata foundation. It adds pure decisions from the Build55 privacy policies. It has no Android integration, filesystem access, network client, inference engine, FFI or executable tool actions.

The foundation was verified against `work/Ripple-build56-rust/validation/receipt.json` (SHA-256 `5d0aaf4918f6fb918a1b9ab7b126336d9e87b5d06d69a6bfc29b556cb7562008`). Its routing, metadata and 22 protocol tests are unchanged. The original foundation and privacy staging remain frozen; this reviewed merge modifies only the isolated Build56 source. No device action occurred.

## Pure privacy scope

| Rust policy | Kotlin source contract |
| --- | --- |
| Fresh Ghost default, default changes, new-chat retirement, forced no-learning | `GhostPreferences.kt`, `LumoSupport.kt`, `GhostModePolicyTest.kt` |
| Cookie acceptance defaults off; third-party cookies always refused | `BrowserPrivacySettings.kt`, `BrowserPrivacy.configureCookies`, `BrowserPrivacySettingsTest.kt` |
| Ordinary profile close preserves its jar and blocks background workers; Ghost close discards and never reuses its profile | `BrowserPrivacy.closeSession`, `GhostBrowserSessionsTest.kt` |
| Brave/DuckDuckGo only, exact query/plan/settings approval within one live turn, stale settings/owner refusal, provider-owned search disabled | `GhostOnlinePolicy.kt`, `OnlineSourceSettings.kt`, `GhostOnlinePolicyTest.kt` |
| Description-only Ghost media, one request's photo approval, originals absent from prepared outbound copy | `OnlineMediaProcessing.kt`, `GhostOnlinePolicyTest.kt` |

The permanent Developer option stores only the fresh-chat mode default. Turning it off does not deprivatize the live Ghost chat. Starting a new chat or closing its actual owner discards private context; reopening uses the saved default with empty private context. Temporary per-chat overrides do not rewrite the default. The caller must retain the existing guard against unresolved ordinary attachments, an open picker or a transition before replacing an owner.

First-party cookie acceptance is a separate explicit setting, also applied to Ghost browser profiles. An ordinary chat's profile can persist independently of its current process-local owner. A Ghost profile is never reused. Disabling cookie acceptance does not itself erase previously stored cookies; explicit cookie clearing remains a separate operation.

`GhostSearchTurn` holds borrowed approval keys in RAM only. Create one per real turn, retire it with that owner, and check `approved_plan_is_current` at every search/page/redirect checkpoint using fresh settings and owner facts. Its returned source plan is not a transferable permission capability. No request/approval structure implements `Debug` or serialization. Query validation preserves the Kotlin 1,024 UTF-16-unit bound, exact spelling/whitespace and ISO-control refusal. No query, fingerprint, photo or chat is written to test evidence.

The Ghost media helper is deliberately limited to the Ghost branch. `GhostMediaRequest.resolve` is a preparation decision, not a transport permission. Its cached-approval and no-photo paths do not themselves enforce current owner liveness, matching the Kotlin helper. The Android bridge must recheck the exact owner and prepared attachment removal at transport checkpoints. `validate_ghost_description` exposes those pure checks but does not invoke them automatically. The crate does not produce descriptions, inspect images or sanitize attachments.

## Validation

Fresh Rust 1.99.0 compilation and Node 24.19.0 WASI execution passed **42 tests: 20 privacy cases plus 22 unchanged foundation cases**, with zero failures, ignored or filtered tests. The existing isolated pinned toolchain was reused, with no downloads or dependencies. Cargo used `--locked --offline --jobs 1 --target wasm32-wasip1`; Node WASI had no preopened directories or environment. Its experimental warning is retained in the log.

The new cases translate source-defined Kotlin expectations and boundary cases; this is not a differential JVM execution or Android/runtime privacy test. Original staging references remain in `work/tooling/build56-rust-privacy-port-r1/staging/validation/receipt.json`; the successor source and fresh integration evidence are recorded externally in `work/tooling/build56-android-migration-r2/receipt.json`. The successful integration runner restored all six process environment variables it touched and PATH; its first restoration-check failure is preserved separately.

Use the portable explicit-path, external-target invocation in [README.md](README.md). The staging-layout-specific wrapper was not merged. The source changes are `src/privacy_policy.rs`, `tests/privacy_policy.rs` and the single `pub mod privacy_policy;` line in `src/lib.rs`; existing routing, metadata, protocol tests and Cargo dependencies are unchanged.

## Android work still required

- No JNI/Android Rust library, callback bridge or Android compilation exists for this port.
- The host must establish exact live owners, task matching, Main-thread replacement, generation/cancellation guards, rotation retention, actual close vs pause semantics and Developer preference authorization. Rust returns retirement decisions; it does not clear chat data or cancel work.
- The host still creates random process-local browser capabilities, hashes workspace/chat identities, attaches isolated supported WebView profiles, applies cookie settings, blocks retired service workers and performs asynchronous deletion/explicit clear barriers. Unsupported profile providers must continue to fail closed. Explicit external browsers keep their own cookies.
- The host still obtains fresh consent, serializes prompts within a turn, constructs complete settings fingerprints and revalidates network requests/redirects. This crate neither authorizes nor sends traffic.
- Local image description, immutable outbound copies, original-attachment removal, photo/camera/export disposal, no-learning/history/memory persistence guards and Ghost capture/search routing remain in the existing Android implementation.

These tests establish pure policy decisions only. They do not establish a complete Rust rewrite, Android privacy enforcement, memory erasure, runtime performance or power improvements.
