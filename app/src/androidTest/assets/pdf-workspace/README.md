# Beta127 synthetic BentoPDF fixture

`ripple127-synthetic-input.pdf` is newly generated, non-sensitive test data for
`BentoPdfLiveInstrumentedTest`. It contains no user document or external source
content. It is an unencrypted PDF 1.4 with two US Letter portrait pages, standard
Helvetica fonts, selectable text, no annotations, forms, or document open action.
ReportLab `Canvas(invariant=1, pageCompression=0, pdfVersion=(1, 4))` produces stable
bytes; generating it twice in the bundled runtime produced identical bytes.

Input SHA-256:
`eb6202d706e8d48b23a0655103e099b75d9f516fe57c961191b71fdd8eaafc36`

The fixture is 3,577 bytes. Page 1 contains `RIPPLE127PAGEONE`, and page 2 contains
`RIPPLE127PAGETWO`. Each page has exactly one standalone `RIPPLE127ORIGINAL` token.
The live browser test replaces all occurrences with `RIPPLE127EDITED`, exports a
new PDF, records its path and SHA-256, and checks that the input hash is unchanged.

## Required host verification after the live test

Android interaction and a browser download alone do not prove a correct edit.
Keep the test's `full_pdf_edit_test_passed` value false until the following host
checks pass against the actual downloaded file, without rewriting that output:

1. Push this exact fixture to `/sdcard/Download/ripple127-synthetic-input.pdf` on
   the separate synthetic emulator. Keep both source and device input hashes.
2. Run the existing opt-in `bentoPdfLive=synthetic` test. Pull its
   `files/validation/ripple127-bentopdf-live.json`, stage screenshots, and recorded
   downloaded output. Confirm the host output hash matches `output_sha256`.
3. Open the original and actual output with `pypdf` or `pdfplumber`. Require two
   pages in the same order and unchanged page sizes. Each distinct page marker
   must remain on its original page. Require exactly one `RIPPLE127EDITED` per
   page, zero `RIPPLE127ORIGINAL` anywhere, and preserved surrounding sentences
   and page footers. Text extraction failures are failures to verify.
4. Render all original and output pages with Poppler `pdftoppm -png`. Visually
   inspect both output pages for the replacement, preserved markers and order,
   readable surrounding text, and no clipping, overlays, missing glyphs, blank
   pages, or unexpected layout changes. Compare with the original renders.
5. Confirm the original source and device fixture hashes remain unchanged and
   the output is a distinct readable PDF. Record host checks and rendering review
   in a separate validation report; do not alter the downloaded PDF or claim the
   full edit gate passed solely from the instrumentation JSON.

Host preparation on 2026-10-07 used the bundled ReportLab and `pypdf`, extracted
both original pages, and rendered both with Poppler for visual inspection. This
provenance records fixture preparation only; live export verification is a
separate gate.
