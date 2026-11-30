The `android_probe` example exercises the same Rust provider API used by JNI. It accepts only local model/projector/config paths plus a human profile name. Prompts and the 64 x 64 red-on-blue RGB image are fixed in source. No private text, external image, repository URL, or model download is accepted.

Preparation command, requiring root's heavy slot:

```powershell
& work/build57-engine/Build-Provider.ps1 -RootCompileGo -Which BuildProbe
# Optimized correctness run after the initial dev probe:
& work/build57-engine/Build-Provider.ps1 -RootCompileGo -Which BuildReleaseProbe
# Explicit Vulkan-capable probe (requires its own compile lease):
& work/build57-engine/Build-Provider.ps1 -RootCompileGo -Which BuildReleaseProbe -EnableVulkan
# Optimized ARM64 JNI; the default target remains x86_64:
& work/build57-engine/Build-Provider.ps1 -RootCompileGo -Which BuildReleaseJni -AndroidTarget aarch64-linux-android -EnableVulkan
# Build the CPU numerical harness without executing its Android ELF:
& work/build57-engine/Build-Provider.ps1 -RootCompileGo -Which BuildCoreTests
```

Expected artifact: `work/build57-engine/provider-target/x86_64-linux-android/debug/examples/android_probe`. Root must copy/strip a fresh executable and own any device placement/execution/cleanup. This document does not execute it or assume any existing remote file.

`BuildCoreTests` links the Android `mistralrs-core` library test harness in the same isolated debug target, without running it. Root can execute only the filter `vision_models::lfm2_vl::vision::patch_trim_tests` for the four fixed full-padding-versus-trim numerical checks; their predeclared F32 tolerance is absolute 2e-4 plus relative 2e-4. A provider compile alone does not establish those numerical results.

`BuildReleaseProbe` instead writes `work/build57-engine/provider-target/x86_64-linux-android/release/examples/android_probe` with opt-level 3, thin LTO and one codegen unit. It retains the same prompts, deadlines and acceptance checks; optimized diagnostic elapsed times are still not a comparative benchmark. Preserve the dev failure and its exact binary/source evidence.

Invocation after root places the exact files in an owned temporary directory:

```text
android_probe fast /owned/LFM2.5-VL-450M-Q8_0.gguf /owned/mmproj-LFM2.5-VL-450m-Q8_0.gguf /owned/config
```

`config` must contain the pinned original `config.json` and `processor_config.json` from `model-assets/fast`. The existing local weights are under `work/tooling/build55-fast-model-qa-r1/pack`. Admission completes before constructing the upstream loader; the worker sets offline mode and uses no token source.

The optional cache argument accepts only `dense`; omitting it also selects the upstream standard cache, reported as `standard`. Former compressed-cache names are rejected. F32 model activation does not establish stored cache dtype: the upstream CPU cache can retain F16 K/V. Earlier frozen probe logs used the unverified `f32` label and remain preserved. The sampler seed remains 5701.

Standard mode reports `standard_cache_storage` at the same terminal-before-reset and post-acknowledgement boundaries. Per-layer K/V rows include actual stored F16/F32 dtype and live tensor geometry. Aggregate live numeric bytes and tensor payload bytes are separate from deduplicated backing Vec length/capacity, which may include unused slots. Narrow tensor aliases are observed without copying values. The oracle requires nonzero live storage before reset and zero live vectors/numeric bytes afterward; retained backing capacity is reported rather than assumed freed. Model weights, recurrent state, scratch, tensor/Arc metadata and allocator rounding are excluded. This accounting remains separate from actual process RSS/PSS samples.

An optional backend argument after the cache selects `cpu`, `vulkan` or `vulkan-software-test`; the old four/five-argument invocations remain CPU. For example, append `dense vulkan` for hardware Vulkan or `dense vulkan-software-test` for a deliberately labeled emulator/software test. Vulkan must be explicitly compiled with `-EnableVulkan`; otherwise those selections fail. Hardware mode rejects software adapters. Selected GPU runs report actual adapter information and require at least one prepared GPU matrix layer plus an increase in completed GPU products and batch rows during every successful generation. CPU embedding lookup and preparation do not satisfy that work gate. Unsupported formats and load-budget exclusions remain explicitly retained Rust CPU layers; submitted GPU work never retries on CPU.

`-EnableVulkan` uses separate `*-Vulkan` build logs/results. `-AndroidTarget aarch64-linux-android` selects ARM64/API29 and appends `-Arm64` to those evidence filenames; it does not change the default x86 target or its log names. Its outputs are under `provider-target/aarch64-linux-android`. CPU and GPU executions still require separate actual runtime evidence; compiling either feature or target does not establish device support or speed.

The probe loads once, runs text, synthetic RGB, then the same text again, with greedy sampling, seed 5701 and at most 16 output tokens. It requires nonempty streamed output, stream/final agreement, token bounds, joined per-request reset, identical text results before/after the image request, and joined final release. The optimized probe additionally requires the synthetic image answer to contain both English words red and blue, ignoring case and accepting punctuation; it emits `fixtureColorMatch` for that case (null for text-only cases). This fixed image-content check does not certify all five models or mathematical parity with C++. Elapsed load, request-including-reset, release and whole-work times are diagnostic only; the preserved dev build is unoptimized and they are not speed benchmarks.

The optional seventh argument selects `smoke` (the unchanged default) or `long-context`. For example, append `dense cpu long-context`. The latter runs the same text-before / middle-request / text-after reset sequence, with no image. Its deterministic middle reference places `CALYPSO` once near the beginning, followed by 100 neutral inventory sentences, and asks for that exact uppercase word. The predeclared quality oracle is final output, after surrounding whitespace is trimmed, exactly `CALYPSO`; punctuation and other words fail. Actual reported middle prompt tokens must fall in 1800–2400 and remain within the engine's 4096-token total context admission, including output reservation. The case emits separate `referenceWordMatch` and `longContextTokenRangeMatch` values. A failure is a baseline ability or fixture limitation and must remain visible rather than prompting an outcome-based oracle change.

The next probe source also emits first complete UTF8 answer-delta latency, last-minus-first answer-delta span and intervals between answer deltas, all in microseconds. These are observable stream-event timings, not exact token timings: one UTF8 delta can contain multiple tokens, and final usage can include stop tokens. Existing request elapsed time includes ordered reset and cache accounting. Do not derive a comparative speed claim from one synthetic run.

Load deadline is 180 seconds and each request deadline is 90 seconds. Reset/shutdown must join before successful retirement. Root must enforce an external owned-process deadline because a blocked native/kernel join cannot be made hard-bounded by dropping its Rust future. The existing Android worker provides this containment for the app path.
