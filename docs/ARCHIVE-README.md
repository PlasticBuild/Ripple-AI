# Ripple — Build 67 / vc192 source candidate

- Optional LOCUS-2B finds a described area in a capture, previews its box, and passes the selected crop into Ripple's existing tools.
- LOCUS uses a native Rust CPU runtime in a disposable Android process. Its 7.76 GB model download is optional and comes directly from the pinned upstream repositories; weights are excluded from the APK and source archive.
- Capture toolbars and selection bubbles swipe up/down with smooth movement between their dock edges without visible move arrows; captures support two-finger zoom/pan. Google AI conversation handling, mixed-language translation and curved-line OCR are updated.
- Build and release verification are recorded separately. This candidate is not a published release until the matching delivery record confirms phone acceptance and GitHub publication.
- See [native LOCUS integration](docs/locus/NATIVE-BRIDGE.md) and [upstream licenses](docs/locus/UPSTREAM-LICENSES.json). LOCUS is a selection tool, not a replacement OCR or chat model.
- The 45 inherited native libraries retain the delivered Build 66 bytes. Some inherited binaries predate the reconstructed source; source equivalence or bit-identical rebuilding of those binaries is not claimed. The new LOCUS library has its own source and build proof.

The older export documentation below is retained as historical context. Current release metadata is in `RELEASE-IDENTITY.json` and current changes are in `app/src/main/assets/ripple-patch-notes.json`.


Release notes and new commit messages follow the [specific bullet-point format](docs/RELEASE-NOTES-STYLE.md).

# Ripple — Build 60 (preserved export documentation)

This public corresponding source accompanies Ripple-Build60-vc137.apk (SHA-256 0e2fae87be4fb53c518caa90262c785146b2b7b410d2b28dea67da87f15fd6bd).
Ripple combines on-device and online chat, screen selection, OCR, translation, voice and optional tools.

Application/Rust source and original third-party licenses are retained. The development repository and optional Document Tools ZIP remain private.
Large document engines are absent from this APK and archive; its three original catalogs and import catalog remain byte-exact.
The public Gradle recipe replaces only prevalidation/removal of those absent private payloads with exact thin-catalog checks.
public-source/original-build.gradle.kts preserves the exact signed build recipe; PUBLIC-SOURCE-MANIFEST.json records each export-only delta.
Historical absolute paths in three native provenance JSON files are anonymized; original hashes/flags stay, and only changed input hash rows in four native proofs are rebound.
Pinned JNI objects retain their original embedded compiler path strings; their bytes are not edited or stripped. Private validation logs are excluded.
These metadata transforms do not rerun native tests or upgrade qualification. Source packaging is not fresh-machine build evidence.

Use Python 3.11+ public-source/Rebuild-Public-Source.py --check-only first. For assembly supply JDK21, Android SDK37.1/build-tools36.0.0 and a fresh external output as described by --help.
Gradle/Maven/Cargo dependencies and toolchains require their upstream downloads; fully offline or independently bit-identical rebuilds are not promised.
Native source/compiler recipes, relative Cargo dependencies, shipped prebuilt JNI and required proofs are included. Rebuilding native code requires refreshing its real verifiers.
Signing keys/user data/optional chat models are excluded. Use your own signing key; it cannot update the original signed installation.
The public build does not bundle Aux Mono; no commercial-font input is required to rebuild it.

GeckoView157.0.20261005135250 exact Firefox source/API sources are under third_party/geckoview, with MPL and third-party notices.
The five minimal Qualcomm/dispatch runtime objects remain solely within this application's app/src/litertNpu incorporation tree, accompanied by all seven notices and runtime manifest.
QAIRT terms grant object-code distribution as incorporated in an application; they do not grant standalone SDK redistribution. Do not extract/resell these as an SDK.
Official source/provenance directions are preserved in LiteRT-NPU-ORIGINS.txt and Gecko UPSTREAM.json. No broad SDK archive is included.
Retain every license, attribution and notice. Separate components retain their own terms.

If source ZIP parts are present, run Reassemble-Ripple-Source.py beside them; it verifies every part and complete ZIP and refuses overwrites.
SHA256SUMS.txt identifies all public delivery files. No updater credentials are embedded.
