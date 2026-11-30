# GeckoView 157 release source and notices

This directory preserves the full published Firefox 157.0 release-source archive,
the exact `157.0.20261005135250` Java API sources for both ABI modules, primary publisher
metadata and license texts. It is source-distribution material, never APK assets.
The APK contains only the selected ABI engine, its runtime data, MPL text,
attribution and the unchanged preprocessed Mozilla runtime license page.

The module POMs identify Mercurial revision `737ec77d798755890b062aab541a90d6c75afd19`. The full source archive
is from the official Firefox 157.0 release directory. This preserves the published
source association; the native binaries have not been rebuilt or reproduced here.
Java source jars alone are not corresponding source for the native engine.

Run `python Verify-Inputs.py` from any directory to read and hash every preserved
member against `RIPPLE_SOURCE_INVENTORY.json`. That script never downloads, deletes,
extracts or modifies files. Inspect `UPSTREAM.json` for exact source coordinates,
publisher verification methods, engine identities and notice derivations.

Use the upstream build instructions in the release archive to investigate a native
rebuild. Additional toolchain/dependency retrieval may be required; this package
does not claim a clean offline or bit-for-bit engine build. No engine was built
during staging. Do not put the `.tar.xz` or API-source jars in app assets.

`notices/mozilla-third-party-source-template.html` is the exact-revision source
template and contains conditional build directives. `notices/mozilla-runtime-license.html`
is the actual preprocessed page extracted, with CRC/length/SHA verification, from
both official AAR `assets/omni.ja` archives; both ABI copies are identical.
`notices/mozilla-source-LICENSE.txt` is Mozilla's original root pointer, not the MPL
text. The full MPL is `MPL-2.0.txt`. All notices remain unchanged; no Mozilla logo
or branding is introduced into Ripple's UI.
