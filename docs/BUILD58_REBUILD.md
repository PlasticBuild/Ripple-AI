# Build 58 source, native code and optional document pack

Build 58 is versionCode 134. This guide supplements the retained
`docs/BUILD57_REBUILD.md`; that guide's Build57 names describe the inherited
inference layout and verifier, not the current app version or current acceptance.
Keep the original README, `source-origin.json`, `build57-origin.json`, patch
records, licenses and historical validation records unchanged.

The source ZIP is a source snapshot with integrity records. It does not bundle
Cargo registry sources, Maven/Gradle dependencies, npm dependencies, toolchains,
optional chat/speech model downloads, signing credentials or private QA evidence.
It is not a complete offline-reproducible distribution and does not promise a
byte-identical APK from an unrelated toolchain/cache.

## Included native source and provenance

The portable Android project contains these relative roots:

```text
rust/ripple-core/             # GPL-3.0-or-later local routing/image kernels
rust/ripple-android/          # GPL-3.0-or-later checked JNI adapter
rust/ripple-scenarios/        # GPL-3.0-or-later bounded scenario domain
rust/build57-engine/provider/ # MIT OR Apache-2.0 Rust inference provider
rust/build57-engine/jni/      # GPL-3.0-or-later inference JNI, wire ABI 2
rust/build57-engine/upstream/ # exact patched Mistral.rs and Candle source
rust/build57-engine/upstream-patches/
rust/build57-engine/model-assets/
rust/build57-vulkan/          # GPL-3.0-or-later source and WGSL shaders
```

Preserve all Cargo manifests/locks, upstream licenses/notices and source-origin
records. The source producer requires the scenario source, lock and full GPL
license; the GPL license copies for ripple-core, ripple-scenarios, inference JNI
and Vulkan must match the app's full `LICENSE` exactly. The provider's MIT/Apache
notices remain alongside its source. Existing third-party licenses and model
metadata/license notices remain in their original trees. These checks preserve
declared provenance; they are not a new legal assessment of third-party licenses.

`docs/LOCAL_SCENARIOS.md` records the independently authored scenario handoff.
Scenario code is not a MiroFish/OASIS/Zep port. Its six JNI methods are linked into
the existing **full** `libripple_core.so`, together with the routing and image
methods. A small scenario-only shared library must never replace that library.
The Rust core/adapter wire ABI 1 and inference JNI wire ABI 2 are separate contracts.
The retired TurboQuant crate/runtime is excluded; historical records may still
describe its prior evaluation.

Both patched upstream Cargo locks, provider/JNI locks, Vulkan lock and local
core/adapter/scenario locks are retained. Relative Cargo paths are checked during
selection. Build/target/Gradle caches and optional model weights are excluded.
The app's declared prebuilt JNI inputs and existing bundled OCR/speech assets are
retained with their notices because Android assembly uses them.

## Rebuild the full core and scenarios

Use a separate writable rebuild copy and external native cache. The existing
script installs the newly built full core into that rebuild copy. Supply your own
explicit tool paths; do not reuse the original workstation's defaults.

```powershell
$app = 'D:/rebuild/Ripple-Build58-source'
& "$app/scripts/build-rust-core.ps1" `
  -AndroidSdk 'D:/tools/android-sdk' `
  -CacheDirectory 'D:/build-results/build58-full-core-1' `
  -CargoHome 'D:/caches/rust56-cargo' -RustupHome 'D:/tools/rust56-rustup' `
  -Abi @('arm64-v8a','x86_64') -Jobs 2 `
  -Node 'D:/tools/node/node.exe' -WithTests
& "$app/scripts/verify-build56-native-bridges.ps1" -ProjectRoot $app
```

The script uses Rust 1.99.0 with the Android targets and the no-preopens
`wasm32-wasip1` test runner, NDK 28.2.13676358 and CMake 3.31.6. It builds tests for
core, scenario and adapter crates before linking. The mandatory verifier covers
both ABIs and all six retained vision/speech/core libraries, including the six
scenario exports. Actual device inference, cancellation and joined retirement
remain separate checks.

Rebuild inference with the explicit-path
`scripts/build57-export/Build-Build57Inference.ps1` recipe in BUILD57_REBUILD.md.
Those script/directory names and the inference proof document's `build: 57` are
retained verifier identities; they do not change the Android identity to Build57.
Record actual optimized JNI bytes, linked receipts and same-ABI runtime results,
then refresh `scripts/verify-build57-rust-inference.ps1` for each selected ABI.
Do not promote old/source-only evidence into runtime qualification.

## Optional document tools

Build58's base APK contains the trusted `document-tools-pack.json` catalog and
three thin PDF catalogs. Heavy PDF/document assets are excluded from the base APK
by its checked Gradle asset transform. The source ZIP retains their source/assets,
licenses, exact alias/omit manifest and `scripts/build-document-tool-pack.py` so
the optional pack can be rebuilt and distributed separately.

The generator is local-only and writes a deterministic ZIP, a matching catalog
and a receipt. It refuses an existing output directory **or an existing source
catalog**. For regeneration, use a fresh disposable copy of the exported source,
retain its original catalog as comparison evidence outside that copy, and omit
only `app/src/main/assets/document-tools-pack.json` from the regeneration copy.
Do not run the generator against a frozen release/source snapshot.

```powershell
$copy = 'D:/rebuild/build58-document-pack-copy'
& 'C:/Python311/python.exe' "$copy/scripts/build-document-tool-pack.py" `
  --source $copy --output 'D:/build-results/build58-document-pack-1'
```

The generator verifies actual decompressed entry hashes and writes the matching
catalog into that disposable copy. Compare its new catalog with the retained
catalog before using it for a build; intentional asset changes require a reviewed
catalog and corresponding new pack. The pack is
`Ripple-Build58-Document-Tools.zip`. Distribute it as a separate optional artifact,
with its actual SHA-256/size and notices. Do not embed the generated ZIP in the
source tree or base APK. Import, remove, reimport, offline PDF editing and lease
retirement require actual packaged-app acceptance; generator success alone is
not that acceptance.

## Android assembly, signing and source delivery

Use the explicit JDK/SDK/cache prerequisites in BUILD57_REBUILD.md. Both current
native proofs must pass before Android assembly. Release remains ARM64,
non-debuggable, R8/resource-shrunk and signed with an external key. Private signing
archives, keystores, credentials and private build logs must stay outside the
source ZIP. A different key cannot update an existing installation signed with
the original key.

The root-owned Build58 signing successor checks Build58/134, current source/unit
evidence, qualified inference JNI and the current full-core proof. It emits a
signed **candidate** with final APK runtime/delivery flags false. It does not
build native code, install an APK or establish whole-app runtime acceptance.

The Build58 source producer requires this guide and the exact scenario/optional
pack inputs, stages a fresh directory, verifies every member, writes ZIP64 and
reads every archived member back. It then rechecks all selected app/engine/Vulkan
source roots. Final source edits must stop during that operation. The archive
contains one `Ripple-Build58-source/` root plus `SOURCE-MANIFEST.json`; member
verification is an integrity check, not a signature or a fresh-machine build.

Publish only the final approved APK, complete source ZIP and optional document
pack with their actual hashes and scoped acceptance results. No current failure,
historical measurement or untested server/backend should be described as passed.
