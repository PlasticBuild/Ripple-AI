# Offline speech model choices

The default is English-only Whisper Tiny Q5_1 (39M parameters). It is included in the APK and prepares a private copy only when needed. It is separate from Local AI chat/vision models and translation language packs.

Optional files come from the upstream whisper.cpp model repository at immutable revision `5359861c739e955e79d9a303bcbc70fb988958b1`. The exact sizes and LFS SHA256 checksums are pinned in `WhisperModelCatalog.kt` and `third-party/offline-speech/provenance.json`.

| Choice | Parameters | Download bytes | Recognition language |
| --- | ---: | ---: | --- |
| Tiny English, included | 39M | 32,166,155 | English |
| Tiny multilingual | 39M | 32,152,673 | Automatic detection |
| Base English | 74M | 59,721,011 | English |
| Base multilingual | 74M | 59,707,625 | Automatic detection |
| Small English | 244M | 190,098,681 | English |
| Small multilingual | 244M | 190,085,487 | Automatic detection |

Users explicitly press Download before a network request. Downloads use HTTPS, bounded sizes, validated resumable ranges and full SHA256 checks before publishing a ready marker. Pause retains partial bytes; Cancel removes them. Delete removes optional private files and returns a deleted selected model to included Tiny English. The included asset cannot be deleted, but its prepared copy can be cleared. An explicitly started download continues after closing the model window or leaving Ripple, with a foreground progress notification and Pause. Approved requests can recover through bounded Android service redelivery; Pause, Cancel and removal revoke them. Android timeouts leave resumable partial files and a paused status. Downloads do not start on boot or app launch.

Optional Base and Small sessions require at least 512 MiB and 1024 MiB of available memory, respectively, and refuse to start during Android's low-memory condition. These are conservative admission checks, not a promise of exact runtime memory usage. The native CPU decoder's existing bounded threads, cancellation and foreground lifecycle remain in force. Larger models can use more resources and take longer; handset accuracy and timing need measurement.

Microphone samples stay in memory and never go to the model download server. Transcript text follows the selected chat provider and online consent settings. Recognition uses an atomic snapshot of the chosen model file and its English/automatic language mode. A missing or damaged selected installation requires redownloading or an explicit choice of the included model.

Primary sources: [OpenAI model sizes and English variants](https://github.com/openai/whisper#available-models-and-languages), [whisper.cpp downloader](https://github.com/ggml-org/whisper.cpp/blob/v1.8.2/models/download-ggml-model.sh), [upstream file metadata](https://huggingface.co/api/models/ggerganov/whisper.cpp?blobs=true), [whisper.cpp memory guidance](https://github.com/ggml-org/whisper.cpp#memory-usage).
