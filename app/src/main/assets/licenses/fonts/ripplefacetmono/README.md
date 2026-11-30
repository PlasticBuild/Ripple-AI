# Ripple Facet Mono — preview 0.1

An original monospaced, polygonal Latin font family created for Ripple. All outlines are independently constructed in the included source. No Aux Mono font files, outlines, metrics or source code were used. The design shares broad genre traits such as flat terminals and chamfered bowls; it is not represented as Aux Mono or an exact match.

## Contents

- Regular 400, Medium 500 and Bold 700 in installable TTF and web WOFF2.
- All printable ASCII, Latin-1 Supplement and Latin Extended-A characters; selected extra symbols, currencies and arrows. Combining accents include mark positioning for decomposed Latin text.
- A fixed 700-unit advance at 1,000 units/em; combining accents have zero advance.
- Local interactive specimen, PNG specimen, CSS, build source and machine-readable validation.

## Use

Desktop: open a TTF file and use the operating system's Install control. Font installation is optional for apps that bundle the font.

Web: include ripple-facet-mono.css, keep its paths to fonts/woff2 intact, and set font-family to "Ripple Facet Mono".

Android/Compose: copy the three TTF files into res/font with lowercase resource names. Register 400 / 500 / 700 in the app's FontFamily. Keep OFL.txt with the distributed app's third-party notices. Do not depend on a system installation.

## License

Released under SIL Open Font License 1.1. Commercial app embedding and redistribution are allowed under the included OFL.txt. Retain the copyright and license when distributing the fonts. No Reserved Font Names are declared. Do not sell the font files by themselves. The app and artwork do not become OFL-licensed. There is no paid Aux Mono license involved in this independent pack. No guarantee of legal clearance is made solely because this was generated.

## Status and limits

This is a usable initial font pack, not a professionally hinted production typeface. The outlines are unhinted: inspect text at actual device sizes before adopting it for small body text. Use it first for headings, labels, numeric displays and branding. Latin script only; use a system fallback for Greek, Cyrillic, Arabic, Indic scripts, CJK and emoji. There is no italic or variable font in this release.

Open specimen.html for an interactive preview. See validation.json for checks. The source requires Python with fonttools, shapely, brotli, uharfbuzz and Pillow. Its build paths and Windows specimen system-font paths are documented in the script and can be adapted for another machine. The geometric drawing is the source of truth; this pack does not rely on downloaded commercial fonts.
