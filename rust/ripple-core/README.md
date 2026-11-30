# Build56 integrated Rust policy core

This crate integrates the reviewed routing/model-metadata foundation and pure Build55 privacy decisions into the isolated Build56 compatibility source. Its scope and missing Android bridges are documented in [PRIVACY_PORT.md](PRIVACY_PORT.md). The original foundation and privacy staging remain frozen and unchanged; the integrated copy has a fresh 42-test WASI result.

## Frozen foundation r1 reference

The foundation originally passed 22 tests before the privacy addition. Current integrated validation is recorded externally in `work/tooling/build56-android-migration-r2/receipt.json` and its test log; compiled outputs and validation context snapshots are excluded from this source crate.

This is an isolated, compiled first step toward the requested Build56 rewrite. It is a dependency-free Rust library, not an Android app. Build55's app, UI, services, native libraries and release artifacts are separate and unchanged by this workspace.

The library contains strict `SIMPLE|CONTEXT` decoding, narrow greeting/arithmetic routing, typed request eligibility, installed/admitted Fast answer selection, fixed capability-module selection and validated exact model metadata. Eligibility requires the caller's explicit deferred main-home-chat scope; an Automatic primary answer in another assistant context is insufficient. It accepts no freeform rewritten prompt or executable action. The core is mandatory; selecting a context module grants no tool, upload, download or provider permission. Fast model identity is pinned to the Build55 catalog revision; weights and projectors are absent.

The decoder, metadata validator and deterministic route borrow their input and do not create heap-owned strings. Known greetings use Unicode lowercase iteration, including the Kelvin-sign case handled by Kotlin's root locale. This is a source property of these small functions, not a measured app speed or memory improvement. Android's UTF-16 length limits and Kotlin whitespace details are covered by tests, including non-BMP labels; raw reply and metadata length prechecks stop at their limits. No `unsafe` code is permitted in this crate.

## Reproduce the tests

The toolchain is pinned to Rust1.99.0. On this Windows host, Rustup1.29.1 was installed under `work/tooling/rust56-cargo` and `work/tooling/rust56-rustup` with `--no-modify-path`, the minimal profile and the `wasm32-wasip1` target. No global PATH, Visual Studio, Windows SDK or administrator installation was needed. Official artifacts and publisher hashes are recorded outside this crate in `work/tooling/rust56-downloads/publisher-receipt.json`.

The general runner accepts explicit existing tool paths and installs nothing. Choose a fresh target outside this source tree. From this crate directory, in PowerShell:

```powershell
$priorTarget = [Environment]::GetEnvironmentVariable('CARGO_TARGET_DIR', 'Process')
try {
  $env:CARGO_TARGET_DIR = '<fresh-external-target-directory>'
  & ./tools/Test-Wasi.ps1 -Node '<node.exe>' `
    -CargoHome '<existing-isolated-cargo-home>' -RustupHome '<existing-isolated-rustup-home>'
} finally {
  if ($null -eq $priorTarget) { Remove-Item Env:CARGO_TARGET_DIR -ErrorAction SilentlyContinue }
  else { [Environment]::SetEnvironmentVariable('CARGO_TARGET_DIR', $priorTarget, 'Process') }
}
```

The script requires the existing isolated toolchain, restores its temporary process environment and runs Cargo with `--locked --offline --jobs 1`. The Node runner supplies no preopened filesystem directories. WASI is used here to execute pure unit tests; it is not an Android/GPU/lifecycle certification or a claimed security sandbox. The integration run used a fresh external target directory, not a source-tree cache.

The equivalent Cargo command is `cargo test --locked --offline --jobs 1 --target wasm32-wasip1 -- --test-threads=1`, with `RUSTC`/`RUSTDOC` and the WASI runner pointing at the isolated tools. See the [Rustup installation guide](https://rust-lang.github.io/rustup/installation/) and [Rust's wasm32-wasip1 target documentation](https://doc.rust-lang.org/stable/rustc/platform-support/wasm32-wasip1.html).

The fresh integrated run passes all 42 policy/metadata/privacy tests, with zero failures, ignored or filtered cases. Its six temporary tool variables and PATH were restored. The earlier integration wrapper's null-versus-empty restoration failure is preserved externally alongside the corrected fresh-target run; all 42 tests also passed in that first attempt.

## Parity boundaries and next work

The current-question classifier policy is ported from Build55; it does not summarize or rewrite earlier conversation. Pure consent/privacy plans are included, but no consent UI, model inference, coroutine deadline implementation, networking, storage, Android lifecycle, UI, audio, PDF/Office engine or JNI bridge has been ported here. The typed 12-second value describes a cooperative deadline; a future runtime adapter must own cancellation and cleanup rather than claim it forcibly terminates a native call. Source-reference hashes and test results remain in the external integration and original staging receipts.

The Kotlin app already executes language-model inference in native C++ llama.cpp/mtmd. A Rust UI/service rewrite would not itself replace those model kernels, Gecko or the PDF/WASM engines. Before moving expensive work, measure cold model load, prompt prefill, decoding, image preparation, model swaps and allocation/copy traffic. Build56's engine plan must evaluate optional Vulkan with a proven CPU fallback, ARM SIMD/NEON coverage and allocation/copy profiling; none is enabled or claimed by this foundation. No new NDK was installed, and no ARM/Android binary has been built or run.

Future integration should retain Build55's privacy/ownership boundaries, original request/history/custom prompts, explicit actions and consent, per-turn exact model identity, cancellation, clear acknowledgments and release/signature/source checks. An FFI/JNI adapter needs its own lifetime/byte-validation tests; this crate currently exports a safe Rust API only.

License: GPL-3.0-or-later. The full license is included in `LICENSE`; the Rust toolchain and separately licensed model engines/weights are not bundled with this library.
