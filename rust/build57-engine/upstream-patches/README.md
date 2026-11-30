# Pinned mistral.rs lifecycle and typed prompt adaptation

Upstream commit: `eec0d063e8375e9d6958483122e35047d385a39d`.

`before/` preserves every original changed file. `lifecycle-and-lfm-context.patch` is a unified diff against those originals, including typed prompt protection, and `manifest.json` records their before and after SHA-256 values.

The SDK adds `Model::reset_request_state(&self).await -> Result<(), String>` and consuming `Model::shutdown(self).await -> Result<(), String>`.

Close or drop the generation response receiver before requesting reset. Reset is an ordered engine command that first retires closed and completed sequences, rejects active sequences and unsupported scheduler/backend/tool configurations, clears prefix/KV/recurrent/encoder/session caches, and then acknowledges completion. CPU plain inference with the default scheduler is the supported path. An error requires consuming shutdown and waiting for joined completion before reporting release. Reset drops live inference buffers; it does not promise allocator-level secure erasure.

LFM2-VL implements the runtime context cap, preserving the original model configuration except for `text_config.max_position_embeddings`. Zero and above-model limits are rejected.

The explicit `RequestMessage::TypedMultimodalChat { prompt, images }` route accepts `TypedPromptSegment::{TrustedControl(String), Text(String)}`, reexported by both core and SDK. Callers provide exact trusted chat framing, BOS if needed, and image placeholders. It adds no automatic template or BOS/EOS. Text uses `set_encode_special_tokens(true)`; controls use false. Segment IDs are concatenated directly. LFM2-VL and Qwen3-VL (also used by Qwen3.5) expand only actual trusted image marker IDs. Typed Qwen sequences never pass through full-prompt decode/reencode. Other vision processors reject this explicit route when images are attached. Legacy routes retain their defaults.

Typed requests reject agents, tools, search, files, sessions, missing max_tokens, and prompt truncation. After image expansion, admission requires expanded prompt count + requested output + 8 <= configured context before prefix lookup/prefill.

Six focused tests cover encoder-cache clear/reuse, LFM context limit validation, literal typed control strings with exact UTF-8 text recovery, genuine LFM/Qwen image markers beside literal markers, and context reservation/overflow. This subagent intentionally deferred compilation and execution under the root build-slot constraint; the parent owns full Cargo validation. The staged Rust toolchain has no rustfmt binary. Receipts record source state at freeze, not a compilation claim.
