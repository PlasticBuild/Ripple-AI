# Build 57 source export and rebuild

Build 57's Android app uses the Rust inference provider/JNI, patched Mistral.rs and
Candle source, and the sibling Vulkan crate. Exporting the Android
directory alone omits these build inputs. This guide describes a portable source
layout and an explicit Windows build recipe. The inherited root README and Build
55/56 validation records describe historical boundaries, not Build 57 acceptance.

The export tools are source-only preparation. A successful export verification
means that the selected files match their manifest; it does not prove that a fresh
machine builds the app, that an inference backend passes runtime tests, or that an
APK qualifies for release. Registry/Maven dependencies and toolchains are **not
bundled**, so this is **not a complete offline-reproducible distribution**.

## Portable layout and selection

The staging directory itself is the exported Android project:

```text
<export>/
  app/ contracts/ gradle/ scripts/ docs/ third_party/ third-party/ ...
  rust/
    ripple-core/ ripple-android/ inference-build/
    build57-engine/
      provider/                 # production provider; Cargo.toml and Cargo.lock
      jni/                      # wire-ABI-2 JNI; Cargo.toml and Cargo.lock
      upstream/
        mistral.rs-3f2515e9b5adc2ac44949c128c50a13b15721294/
        candle-66a8cf184a5a519671454066b1b9efd446ec9f5c/
      upstream-patches/         # original copies, patch records, manifests
      model-assets/             # official config/processor metadata and notices
      tooling/host_rustc_wrapper.rs
    build57-vulkan/             # source, shaders, examples, lock, patch records
  SOURCE-MANIFEST.json
```

These sibling positions preserve existing relative Cargo dependencies; staging
does not rewrite frozen Rust source or manifests. The complete currently patched
upstream trees are build inputs. Their patch records are retained for review; do
not apply those patches again to the exported, already patched trees. Source-origin
records identify the upstream revisions. Original downloaded upstream ZIPs are not
needed to compile this extracted snapshot and are excluded.

`scripts/build57-export/stage_source.py` defines the exact root files and selected
trees. It includes the app, tests, contracts, Gradle wrapper/version catalog,
committed web/PDF/converter source and assets, third-party notices, native source,
model metadata and all selected Cargo locks. Nested PDF.js `build/` files are
required committed assets and are retained. Authored JNI/Vulkan GPL declarations
are accompanied by an exact copy of the app's full LICENSE in each exported crate.

The obsolete standalone `build57-engine` root Cargo prototype, its old `src/tests`,
diagnostic C++ harness and machine-generated build logs are excluded. Production
builds use `provider/Cargo.toml` or `jni/Cargo.toml`, not that historical prototype.
The original `Build-Provider.ps1` is included as provenance, but its workspace-local
toolchain/cache defaults must not be used on another machine. Use the new wrapper
below. Vulkan's historical `Test.ps1` also has local defaults; its source/examples
remain available for an explicit Cargo invocation.

Exclusions cover build/Gradle/Cargo caches, VCS internals, node_modules, local.properties,
environment/credential files, keystores/private-key formats, generated APK/AAB files,
optional downloaded GGUF/safetensors/PyTorch weights, and Rust build binaries outside
the app's declared prebuilt JNI input directories. The app's existing bundled
Whisper speech model, OCR/detector assets and JNI libraries are retained: they are
required Android build inputs with their notices, not optional downloaded chat
packs. Five explicitly named, small original Candle test/example tensor files are
retained so the exported upstream regression tests/examples keep their fixtures.
No personal chat/database/preferences directories are selected. Review the
plan's full member list and exclusions before distributing it; path rules cannot
identify a secret deliberately placed inside an ordinary source file.

## Plan, stage and verify

Use PowerShell 7 and Python 3.11 or newer. Supply absolute paths; the three source
roots must be regular directories, with `build57-vulkan` beside EngineRoot. OutputDirectory must be absent and outside all source roots.
No command deletes or moves existing directories. A failure preserves partial output.
Stop source editing during actual staging. Use distinct fresh paths for plan and
stage; planning does not hash or copy large asset/library contents.

```powershell
$app = 'D:/checkout/Ripple-build57-source'
$engine = 'D:/checkout/build57-engine'
$python = 'C:/Python311/python.exe'
& "$app/scripts/build57-export/Stage-Build57Source.ps1" `
  -ProjectRoot $app -EngineRoot $engine -OutputDirectory 'D:/exports/build57-plan' -Python $python
# Inspect EXPORT-PLAN.json, then explicitly stage into a different absent directory:
& "$app/scripts/build57-export/Stage-Build57Source.ps1" `
  -ProjectRoot $app -EngineRoot $engine -OutputDirectory 'D:/exports/build57-source' -Python $python -Stage
& $python "$app/scripts/build57-export/stage_source.py" verify `
  --output-directory 'D:/exports/build57-source'
```

Stage records SHA-256/size for every copied member and immediately reads it back.
Verify checks all member bytes, exact membership and absence of reparse members.
Neither command creates a ZIP. Create any delivery archive only after verification
and independently verify its names, members and extracted manifest. Keep export
manifests with the delivered source; they are integrity records, not signatures.

## External prerequisites

The tested project tool versions are recorded in the committed manifests. The
portable wrapper targets Windows x86_64 GNU with Rust **1.99.0**, installed Android
Rust target `x86_64-linux-android` or `aarch64-linux-android`, Android NDK
**28.2.13676358**, CMake/Ninja **3.31.6**, and native API **29**. It uses absolute
tool binaries and the checked-in host rustc wrapper; no original workstation path
is inferred. A Linux/macOS host recipe has not been validated by this wrapper.

The Android build needs JDK **21**, Gradle **9.5.0** (wrapper with committed checksum),
Android compile SDK **37.1**, Build Tools **36.0.0**, and the SDK license acceptance
for your installation. The app compiles Java/Kotlin to JVM target 17. AGP **9.3.3**,
Kotlin **2.4.20** and Compose BOM **2026.04.01** are pinned in the version catalog.
Keep Gradle and Cargo caches outside the exported source tree.

An initial online dependency resolution needs the configured Cargo registries and
Gradle repositories (Google, Maven Central, Gradle Plugin Portal, Mozilla and
JitPack). Cargo.lock records crate versions/checksums, not crate source payloads.
Gradle lock/vendor completeness is not asserted. Ordinary Android assembly uses
the committed web assets. Regenerating third-party web bundles additionally needs
Node/npm and their lockfile dependencies; this is a separate, documented staging
step in the existing web scripts. Optional local chat model/projector weights are
acquired separately with the app's existing pinned validation and license notices.

## Build Rust with explicit paths

`Build-Build57Inference.ps1` defaults to a plan, checks required tool paths, and
does no compile unless `-Execute` is present. OutputDirectory must be fresh and
outside the source/Cargo cache roots. It captures a build log/result and restores
all process environment variables it changes. It always uses Cargo `--locked`;
`-Offline` is optional and succeeds only when required dependency sources already
exist in your independently prepared cache/vendor setup.

```powershell
$app = 'D:/exports/build57-source'
$buildArgs = @{
  ProjectRoot = $app
  RustToolchain = 'D:/tools/rust/1.99.0-x86_64-pc-windows-gnu'
  AndroidSdk = 'D:/tools/android-sdk'
  CargoHome = 'D:/caches/cargo-build57'
  OutputDirectory = 'D:/build-results/build57-arm-jni-1'
  AndroidTarget = 'aarch64-linux-android'
  Which = 'BuildReleaseJni'
  EnableVulkan = $true
}
& "$app/scripts/build57-export/Build-Build57Inference.ps1" @buildArgs
# Review the plan. Execute explicitly; online resolution is allowed by default.
& "$app/scripts/build57-export/Build-Build57Inference.ps1" @buildArgs -Execute
```

Other modes are CheckJni, BuildReleaseProbe and BuildCoreTests (CPU reference
harness compilation only, not execution). The Vulkan feature must be compiled
when that backend is offered; compiling it does not establish device support,
model correctness, speed or fallback behavior. The library output is
`<OutputDirectory>/cargo-target/<AndroidTarget>/release/libripple_inference.so`;
the probe is in `release/examples/android_probe` for its mode. Preserve unstripped
artifacts and tool versions as provenance before any separate stripping step.

The wrapper does **not** copy a native library into the app, write native build
receipts, flip runtime/release flags, or weaken Gradle verification. Install only
the actual built ABI in the corresponding `app/src/{debug,main}/jniLibs` directory,
record its real linked/installed hashes and build/runtime evidence in
`rust/inference-build/<abi>.json`, then run the existing static verifier:

```powershell
& "$app/scripts/verify-build57-rust-inference.ps1" -ProjectRoot $app -Abi 'arm64-v8a'
```

The required five ABI-2 JNI exports and 16 KiB LOAD alignment must pass. A compile
is not runtime validation: `releaseBuild` and `runtimeTested` may be true only for
evidence that actually establishes those facts. Existing retained Build56 native
library gates remain mandatory too; regenerate their source-bound proof using
their existing scripts after an authorized native/source rebuild. Those legacy
scripts may still need explicit tool-path adaptation; this export wrapper covers
the new Build57 inference chain, not every historical native build owner.

## Assemble and test the Android app

Set JAVA_HOME, ANDROID_HOME/ANDROID_SDK_ROOT and GRADLE_USER_HOME to your explicit
installations/cache. Current preBuild gates must pass for the selected ABI. Example
commands, after the actual native inputs and proofs have been produced:

```powershell
& "$app/gradlew.bat" -p $app --no-daemon --max-workers=2 -PctsEmulatorAbi=true `
  :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
& "$app/gradlew.bat" -p $app --no-daemon --max-workers=2 :app:assembleRelease
```

Release selects ARM64 and additionally requires optimized, runtime-tested Rust
receipts. Keep release signing keys/passwords external; the existing
CIRCLE_KEYSTORE_FILE/CIRCLE_KEYSTORE_PASSWORD/CIRCLE_KEY_ALIAS environment contract
remains unchanged. A local signing identity is your own; exporting source does not
provide the original private signing key. Do not copy keystores into the source ZIP.

For a fully offline handoff, separately vendor all selected Cargo dependency
closures (JNI/provider/Vulkan and retained Rust bridge manifests), preserve every
crate license, review Cargo's emitted source-replacement configuration, and test
the result with a fresh cache and `--locked --offline`. `cargo vendor --sync` can
combine manifest locks; run it on a fresh staged copy, not a frozen working tree.
Gradle/Maven artifacts, npm sources where regeneration is required, the Gradle
distribution, JDK, SDK/NDK/CMake, Rust toolchains/targets and runtime model fixtures
also need an explicit licensed offline supply. This staging script does not do
that vendoring or claim byte-identical APK reproduction.

## License and validation boundaries

Preserve app GPL-3.0-or-later, provider MIT/Apache notices, upstream licenses and
third-party notices in place. Model config/processor metadata retains its official source/license records; model
weight licenses and redistribution conditions remain separate from code licenses.

Before delivery, run the small export-helper tests, plan the exact frozen inputs,
stage/verify them, rebuild on a separate machine or clean toolchain/cache, and
record actual unit/instrumentation/model/cancellation/runtime/release results.
Preparation-only helper tests do not cover a full multi-gigabyte export, an Android
rebuild, physical device Vulkan, model quality or packaging/signing acceptance.
