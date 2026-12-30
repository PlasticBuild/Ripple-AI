# Ripple AI

[![Donate on Ko-fi](https://img.shields.io/badge/Donate-Ko--fi-FF5E5B?style=for-the-badge)](https://ko-fi.com/plasticbuild)

## Latest stable release

**Build 85 (vc227)** · [Download Android APK](https://github.com/PlasticBuild/Ripple-AI/releases/download/build85-vc227/Ripple-Build85-vc227.apk) · [Release notes](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build85-vc227) · [Source archive](https://github.com/PlasticBuild/Ripple-AI/releases/tag/source-build85-vc227)

## Source and build status

This tree imports the public source export for Build 85 (vc227). The [release identity](BUILD85-VC227-SOURCE-INFO.json) records the changed file hashes and signed APK checksum. The Git commit introducing this tree represents one release snapshot.

Use Android SDK 37.1 and Build Tools 36.0.0. This release includes the pinned Tesseract and ONNX Runtime Android dependencies.

To include document tools, extract `assets/document-tools-pack.zip` from the matching APK and check its SHA-256 against `zipSha256` in `app/src/main/assets/document-tools-pack.json`. Supply its absolute path to Gradle with `-PrippleDocumentToolsPack=<path>` when running `:app:assembleRelease`.

The legacy manifest and rebuild script target Build 60. A clean build from this public export has yet to be verified. The [archived export README](docs/ARCHIVE-README.md) preserves the original notes and third-party notices.

## Release history

- [Build 84 (vc225)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build84-vc225)
- [Build 83 (vc223)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build83-vc223)
- [Build 82 (vc222)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build82-vc222)
- [Build 81 (vc221)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build81-vc221)
- [Build 80 (vc220)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build80-vc220)
- [Build 79 (vc219)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build79-vc219)
- [Build 78 (vc218)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build78-vc218)
- [Build 77 (vc217)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build77-vc217)
- [Build 76 (vc216)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc216)
- [Build 76 (vc215)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc215)
- [Build 76 (vc214)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc214)
- [Build 76 (vc213)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc213)
- [Build 76 (vc212)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc212)
- [Build 76 (vc211)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc211)
- [Build 76 (vc210)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build76-vc210)
- [Build 75 (vc209)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build75-vc209)
- [Build 74 (vc208)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build74-vc208)
- [Build 73 (vc207)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build73-vc207)
- [Build 72 (vc206)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build72-vc206)
- [Build 70 (vc204)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build70-vc204)
- [Build 69 (vc194)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build69-vc194)
- [Build 68 (vc193)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build68-vc193)
- [Build 67 (vc192)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build67-vc192)
- [Build 66 (vc188)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build66-vc188)
- [Build 65 (vc179)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build65-vc179)
- [Build 64 (vc167)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build64-vc167)
- [Build 63 (vc161)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build63-vc161)
- [Build 61 (vc138)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build61-vc138)
- [Build 60 (vc137)](https://github.com/PlasticBuild/Ripple-AI/releases/tag/build60-vc137)
- [Rc1 build 59](https://github.com/PlasticBuild/Ripple-AI/releases/tag/Rc1)

[Browse all releases, previews, and source archives](https://github.com/PlasticBuild/Ripple-AI/releases)
