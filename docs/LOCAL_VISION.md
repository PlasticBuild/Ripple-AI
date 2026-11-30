# Optional on-device vision

CTS uses an in-process CPU JNI library (`libcts_vision.so`) built from llama.cpp
and libmtmd. It does not launch a server, use a loopback API, execute a subprocess,
or send local requests to Lumo. The model files are downloaded separately into
private app storage; the native library contains no model weights.
See [storage and privacy](storage-privacy.md) for model download verification,
snapshot/chat retention, deletion and external-service data handling.

## Pinned build

- llama.cpp revision: `bed0a856606ee4a24a164066f73d2379447033f5`
- Source: https://github.com/ggml-org/llama.cpp
- Source ZIP SHA-256: `01bbacb8ca42458ed9cc2862f866be26d41e177485c81dbf4ec7567c36c32e3b`
- Android NDK: `28.2.13676358`; CMake: `3.31.6`; minimum API: 29.
- Production ABI: arm64-v8a. The optional x86_64 library is debug-only for emulator tests.
- Static C++ runtime, CPU backend, 16-KB maximum ELF page alignment; no OpenMP,
  Vulkan, CUDA, dynamic backend loading, ffmpeg, HTTP or TLS dependency.

Install the pinned NDK and CMake with Android SDK Manager, then from PowerShell:

```powershell
./scripts/build-local-vision.ps1 -AndroidSdk 'C:/path/to/Android/Sdk'
# Optional emulator library:
./scripts/build-local-vision.ps1 -AndroidSdk 'C:/path/to/Android/Sdk' -Abi arm64-v8a,x86_64
# Optional native regression executables (never packaged):
./scripts/build-local-vision.ps1 -AndroidSdk 'C:/path/to/Android/Sdk' -Abi x86_64 -WithTests
```

The script verifies the upstream archive before extraction, builds inside
`build/local-vision`, and copies stripped libraries into Android's standard
`jniLibs` source sets. Run it before the ordinary Gradle build. Generated native
libraries and downloaded source are not committed. Source archives should include
this script, C++/Kotlin files and license notices, not machine-local build trees.

## Model

Build128 retires the SmolVLM-256M choice and keeps five current tiers. The weakest
three packs are required for Fusion; the two larger packs are individual opt-ins.
Standalone mode can use one installed current pack without downloading the Fusion bundle.
Sizes include both files and use decimal bytes:

| Choice | Model and quantization | Download bytes |
| --- | --- | ---: |
| Fast (required for Fusion) | LFM2.5-VL-450M, Q8_0 model + Q8_0 projector | 482,034,272 |
| Balanced (required for Fusion) | Qwen3.5-0.8B, Q4_K_M model + F16 projector | 737,504,352 |
| Quality (required for Fusion) | LFM2.5-VL-3B, Q4_K_M model + Q8_0 projector | 2,257,565,056 |
| High Quality (individual opt-in) | Qwen3.5-4B, Q4_K_M model + F16 projector | 3,413,361,504 |
| Max Quality (individual opt-in) | Qwen3.5-9B, Q4_K_M model + F16 projector | 6,598,688,544 |

The required Fusion bundle totals 3,477,103,680 bytes. Surviving internal IDs,
revision-specific folders, file pins and installed downloads are preserved despite
new display names. A saved retired `fast` selection becomes the new smallest
`balanced` ID; a retired individual download approval is rejected. The changed
bulk request uses `all_standard_v2`: an earlier bulk approval cannot silently
authorize the newly required 3B pack.

Quality, High Quality and Max Quality admission estimates are
4,096, 5,600 and 9,216 MiB of available memory respectively, including headroom above the
files for context, vision activations and the app. These are conservative estimates,
not measured peak usage or a guarantee against running out of memory. Healthy
Fusion requests use Automatic or a separately saved preferred installed tier that
fits; critical memory/heat and the existing pressure safeguards still take
precedence. Changing Fusion preference does not disable Fusion or overwrite the
standalone model selection. A required download need not be loaded on every turn.

Both files are installed as one verified pack. Text-only requests
load just the language model/context; the projector is loaded lazily for the first
request containing an image. A loaded projector shares the existing idle/background
release policy rather than being reloaded for every image.
The runtime preserves Qwen3.5's non-thinking ChatML format. Its additional `llama`
legacy architecture path requires the exact retired SmolVLM-256M name and its verified GGUF
chat template: one BOS, capitalized roles, `<end_of_utterance>` separators and
image-first spacing. Other `llama` models/templates are rejected. This does not
expand the custom-import compatibility profile below or restore SmolVLM to the current
catalog. The `lfm2` path similarly
requires either the exact LFM2.5-VL-450M or LFM2.5-VL-3B model name and that pack's
own pinned GGUF template. A template from one pack is not accepted for the other. It uses one
explicit BOS and ordinary ChatML roles, with no Qwen thinking prefix. Unknown or
changed LFM templates are rejected. All three formats use typed
text/image parts; untrusted message text is tokenized without parsing control
tokens. The separate projector is mandatory for images.

Original model: https://huggingface.co/Qwen/Qwen3.5-0.8B (Apache-2.0).
GGUF conversion: https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF (Apache-2.0).

SmolVLM original: https://huggingface.co/HuggingFaceTB/SmolVLM-256M-Instruct
(Apache-2.0). Verified GGUF template: ggml-org/SmolVLM-256M-Instruct-GGUF revision
`b9e4379657e1450d04d02eec8e345667265b0a00`. This model is English-focused.

Fast uses https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF revision
`1abed04b6fe71314d8c446a1371c03d7c332266d`, under LFM Open License v1.0.
Its original model is https://huggingface.co/LiquidAI/LFM2.5-VL-450M.
The full model/template license, upstream attribution and template-conversion
notice are included in `assets/licenses/lfm2.5-vl-450m.txt`; these are separately
licensed optional weights, not covered by the app's GPL license. The model license
has its own commercial revenue conditions. Smaller size is not a guarantee of
equivalent multilingual reasoning or transcription; Turkish is not among the
publisher's listed languages.

The LFM450M pack originally replaced an earlier SmolVLM-500M candidate using a new revision-specific
private folder. Old files are never accepted as this new pack or automatically
deleted. Installing a missing pack still requires explicit download approval.
The retired 256M selection now resolves to this current smallest tier; a missing
pack produces setup rather than silently downloading or sending the request online.

Quality uses [LiquidAI/LFM2.5-VL-3B-GGUF](https://huggingface.co/LiquidAI/LFM2.5-VL-3B-GGUF)
revision `6f730e9a2c454e8af9adc29db58e638e01e5957f`, with its own Q4_K_M language
model and matching Q8_0 projector. Its verified language and projector output
widths are both 2,048. The exact 5,436-byte GGUF template is reproduced in
`local_lfm3b_template.h`; the full model/template LFM Open License v1.0 and
conversion notice ship in `assets/licenses/lfm2.5-vl-3b.txt`. Its commercial
revenue conditions also apply to these separately licensed optional weights.

The [publisher's comparison](https://www.liquid.ai/blog/lfm2-5-vl-3b) evaluates all
models with reasoning disabled in the same vLLM harness. LFM3B approaches Qwen4B's
mean vision score and performs well on everyday photos, counting and grounding;
Qwen4B leads on several document, reasoning and tool tasks. LFM3B's complete pack
is about 34% smaller than the selected Qwen4B pair. Those published evaluations
do not measure these quantized GGUF packs in Ripple. The original build126
55-request object experiment used the historical Smol256M/LFM450M/Qwen0.8B
catalog; relabeling tiers does not transfer those results to the 3B/4B/9B packs.

High Quality uses [unsloth/Qwen3.5-4B-GGUF](https://huggingface.co/unsloth/Qwen3.5-4B-GGUF)
revision `e87f176479d0855a907a41277aca2f8ee7a09523`, under Apache 2.0, with its own
Q4_K_M language model and F16 projector.

Max Quality uses [unsloth/Qwen3.5-9B-GGUF](https://huggingface.co/unsloth/Qwen3.5-9B-GGUF)
revision `3885219b6810b007914f3a7950a8d1b469d598a5`, under Apache 2.0, with its
Q4_K_M language model and matching F16 projector. Repository LFS size/SHA pins
and bounded GGUF headers were checked; both output widths are 4,096 and the
language architecture is `qwen35`. Full weight downloads/SHA verification and
actual 9B inference are not implied by those structural checks.

The [official 9B model card](https://huggingface.co/Qwen/Qwen3.5-9B) reports higher
scores than 4B on MMLU-Pro (82.5/79.1), IFEval (91.5/89.8) and OCRBench (89.2/85.0),
but lower scores on some tasks, including AndroidWorld (57.8/58.6). These upstream
results inform the optional choice; they do not certify these quantized packs or
Ripple's phone performance. The [Liquid 3B card](https://huggingface.co/LiquidAI/LFM2.5-VL-3B)
reports 20 tokens/s on Galaxy S26 Ultra using its own configuration. That is vendor
evidence, not a Ripple measurement. The 450M publisher comparison uses Smol500M,
so it does not prove a measured gain over the retired 256M pack.

All current packs retain the existing
4,096-token native context, four-thread cap, typed text/image path and foreground
release policy. Their upstream long-context limits do not expand Ripple's limits.

These small models can be wrong, especially on tiny text, detailed identification or
multilingual translation. Existing OCR/translation remains responsible for accurate
word coordinates. Do not replace those coordinates with model-generated boxes.

## Runtime contract

`LocalVisionRuntime.initialize(context)` registers background/low-memory cleanup.
`generate(modelPath, projectorPath, systemPrompt, messages, maxOutputTokens=256, onDelta)` suspends on
an IO worker. `onDelta` receives incremental complete UTF-8 strings on that worker;
the return value is the complete answer. Cancelling the owning coroutine interrupts
native model loading, vision evaluation and token generation. `cancel()` and
`release()` are nonblocking explicit controls. Explicit chat/capture operations enter
`userRequest` before preparation; opted-in maintenance enters `automaticRequest`.
The request-owner gate cancels both active and queued work on Stop, including work
still preparing OCR or attachments. Stop remains paused across a restart until a
new explicit local action; automatic jobs cannot resume it. Leaving the foreground
cancels foreground request owners, while automatic work retains its own scheduler
constraints. These Kotlin lifecycle checks are separate from native inference tests.

Only one generation runs at a time. Model/context weights may remain warm for 60
seconds, then are released; background/low-memory events release them sooner.
Every request replays supplied conversation history and clears the prior KV memory.
It never silently truncates messages or attachments. Limits: 48 messages, four
images, 64 KiB of UTF-8 text, 16 MB per encoded image, 4,096 context tokens and 256
answer tokens by default. Callers can request 1–1,024 output tokens; screen processing
uses a larger 768-token budget. Both Kotlin and JNI validate the requested limit,
and prompt capacity reserves that same budget. Images are decoded with sampling, resized to at most 768 pixels per
edge, and limited to 256 visual tokens each. Requests exceeding token capacity
receive an explicit new-chat/shorter-input error.

## Validation

`LocalAiStageBenchmarkInstrumentedTest` is an opt-in diagnostic added in build 104
(`runLocalAiStageBenchmark=true`). It uses already installed Fast and Balanced
packs by default; `benchmarkProfiles` may explicitly choose one or two installed
catalog profiles. Inputs are generated text and a red-square image, never a saved
chat or snapshot. The report records which profiles were actually measured.
It records released-runtime/warm text and image timings, raw streaming parity,
active cancellation, recovery and an explicit `TRIM_MEMORY_UI_HIDDEN` callback.
Success requires every required stage to be observed, including loaded-to-released
model mappings. Missing or skipped safety stages are incomplete diagnostics.
There is no download or change to the selected model/provider/Stop preferences.
Sampled PSS is not peak memory, released weights are not a cold OS file cache,
and a simulated hidden callback is not a real background gesture. The work-only
runner has a hard deadline and preserves installed data if it must stop a wedged
benchmark process. Results must retain those limits when reporting performance.

`LocalVisionRuntimeTest` checks bounds without loading native code.
`LocalVisionInstrumentedTest` performs real model inference with synthetic inputs;
provide `modelPath` and `projectorPath` as instrumentation arguments pointing to
readable local files. Without these arguments it is explicitly skipped. Test in
airplane mode after model provisioning. Record first-load and warm response times,
peak memory, cancellation latency, multi-turn/image outputs and app background
cleanup on physical devices; emulator timings are not phone performance claims.

`FastPromptDiagnosticInstrumentedTest` is now an explicitly ignored historical
Smol256M diagnostic. Its former opt-in (`runFastPromptDiagnostic=true`) used
the retired Fast pack; it is not a runnable test of the current LFM450M tier.
It ran one synthetic text question with three system prompts, a 64-token limit
and a 60-second deadline per request; no images, memories or gallery content are
read. It records the raw answer, first-token/total timing and echo-guard result
separately. A successful test means the records were collected, not that answers
were accurate. The build 98w emulator run completed in about four seconds: the
former 718-character prompt echoed settings instructions and was rejected;
both shorter prompts avoided that echo but incorrectly called a ripple a small
cloud. Build 98w then adopted the concise boundary prompt. Later builds revised
the main-chat prompt and added current capability instructions; that historical
diagnostic does not validate every current prepared prompt. Native templates,
model weights and sampling were unchanged by the prompt experiment.
Deterministic typed settings commands still execute in app code.
The subsequent build 98x live main-chat Fusion check returned `Hello.` for
`Say hello.` without an instruction echo, but the UI appeared slower than the
isolated diagnostic. That interaction was not timed or instrumented by stage;
its latency and cause are unmeasured. The isolated test bypasses chat memory,
gallery retrieval and UI dispatch, uses a different question and a smaller output
budget, and is not an end-to-end responsiveness benchmark.

Upstream native license notices ship in `assets/licenses/local-vision.txt`.
The optional model's full Apache-2.0 license and Qwen/Unsloth provenance ship in
`assets/licenses/qwen3.5-0.8b.txt`, including the upstream Alibaba Cloud notice.
`assets/licenses/smolvlm.txt` includes the SmolVLM Apache-2.0 license, original
HuggingFaceTB sources and pinned ggml-org conversion revisions, including the
historical SmolVLM-500M candidate. LFM's separate notice is described above.

The optional CMake flag `CTS_LOCAL_VISION_TESTS=ON` builds `cts_chat_template_test`
(catalog/model rejection, exact Qwen/SmolVLM/LFM framing, role spacing and BOS policy)
and `cts_text_parity`, an
Android command-line regression executable that is never packaged in the APK.
Run it with the model and projector paths. It compares the direct text path against
the pinned libmtmd path for Unicode, literal control tokens, embedded NUL, empty
parts and conversation history. It also compares exact next-token logits and
positions across a 512-token batch boundary. Its projector-load timing and RSS
delta describe that test device only; they are not universal performance claims.

In the October 2 emulator run, all eight tokenization cases matched, the 822-token
prompt ended at position 822 in both paths, and next-token logits were exactly
equal. Avoiding projector initialization saved a measured 1,322 ms and about
200 MiB of resident memory in that test. Real installed JNI text, synthetic-image
and cancellation/recovery tests also passed. Physical-phone timing remains to be measured.

The final October 3 LFM-enabled library was checked on an x86_64 Android emulator
with Fast and Balanced: text/history, a synthetic red square, streaming,
cancellation, recovery and context bounds. Quality was also retested using its
already-installed weights through the final build98j Android APK: all four tests
passed for text/history, synthetic vision, bounded UTF-8 streaming and coroutine
cancellation/recovery. The installed APK's x86_64 library matches the final native
artifact. The exact-format golden test covers all three prompt formats. These are
runtime checks, not an accuracy or phone-speed benchmark. The LFM run changed the
Turkish repetition `çığ` to `Cığ`, and screenshot transcription can also lose
diacritics. The optional diagnostic flag `--english-focused` reports model-quality
differences separately from UTF-8 transport and context-limit failures. The
dedicated OCR/translation pipeline is unchanged. No private screenshot is used.

## User-imported local model packs

Ripple can import compatible local model and vision-projector GGUF files selected through Android's file picker. They are copied into app-private, backup-excluded `noBackupFilesDir/imported-local-models/<id>` storage. The verified built-in download remains separate. An import never replaces that pack, changes an existing chat's provider or sends model files or diagnostic input online. Importing does not select a provider automatically; a local connection must explicitly reference the newly committed model ID. Multiple connections can share one imported model, without duplicating its files.

The current compatibility profile is intentionally narrow: Qwen3.5-0.8B tensor topology with the supported Qwen3.5 tokenizer and exact ChatML/non-thinking template, paired with its 1024-dimension Qwen3VL vision projector. Compatible quantizations and fine-tunes may work; a different architecture, tokenizer, template, projector or tensor layout is rejected. Supported tensor encodings are F32/F16/BF16 and the common Q4/Q5/Q8/K-block formats accepted by the validator. A `.gguf` extension alone does not establish compatibility. Normal UI labels remain “Local AI”; the technical family name is used when explaining which files can be imported.

Each selected model is limited to 2 GiB and its projector to 512 MiB. Import checks available storage plus a 64 MiB reserve, computes SHA-256 during copying, bounds metadata counts/string sizes and checks tensor dimensions, offsets, file extents and overlap before native loading. It then runs tiny synthetic text and image requests locally to ensure both components initialize with this runtime. These checks establish format/runtime compatibility, not the accuracy, provenance or trustworthiness of custom weights. The manifest is committed only after both files pass; a cancelled or failed import cannot replace a working pack. Interrupted private staging files are cleaned when the import manager next refreshes.

Model deletion is explicit and separate from deleting a provider connection or chat. Deletion stops/releases only that model's active native request; saved conversations stay in history and report the missing model until the user explicitly chooses another connection. Removing a provider does not remove its imported files. There is no cloud fallback, automatic import, automatic model download or arbitrary model-count limit.

`ImportedGgufTest` and `ImportedModelStorageTest` exercise malformed metadata/tensor bounds, compatibility rejection, commit timing, cancelled/failed probes, free-space/name validation and preservation of other packs/files. `ImportedLocalModelInstrumentedTest` is opt-in with `-e localModelImport true`; it copies the already-installed built-in pack into one temporary imported record, checks the real compatibility fingerprints, runs synthetic native text/vision probes, verifies commit behavior, and deletes only its own imported record. It skips unless the built-in files and enough storage for the temporary second copy are available, and performs no download. Runtime paths, package identity and native inference semantics remain unchanged.
