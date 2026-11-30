# ripple launcher icon provenance

## Current owner-supplied branding — build 128

The default icon now uses the owner's supplied transparent blue mark: one droplet,
two oval ripple rings, and a search handle. Its original bytes are preserved in
`docs/icon-source/ripple-mark-reference.png`; the accompanying lowercase wordmark
is preserved in `docs/icon-source/ripple-wordmark-reference.png`. The app display
name and home/About wordmark are **ripple**. PlasticBuild appears in About rather
than the main header or generic Settings footer. The original AKS Labs credit,
package, launcher-default component, signing identity,
and Hey Ripple wake phrase remain unchanged.

The owner's airport notes requested a larger home logo and a search handle that
points through the center of the ripples. The home mark is 64×43dp (50×33dp in a
compact header), and its adjacent wordmark is now 32sp (24sp compact). The handle
is a straight, round-ended stroke aligned to the outer ripple's center. The same
corrected native geometry now generates the home/About vector, colored adaptive
foreground, themed monochrome layer, regular/round density fallbacks and local
listing icon. The supplied reference PNG remains unmodified; these exports are
derived artwork incorporating the requested handle correction.

Regular/round density exports and the local listing icon use a pale background.
Android 13 themed launchers and Quick Settings use the matching code-native
monochrome silhouette; the launcher supplies Material You colors. The home/About
mark is tinted with the current app palette's contrast-safe foreground, matching
its readable wordmark text.
The launcher export leaves the visible mark within the conservative 66dp safe
circle, including the search tail, rather than relying on a particular OEM mask.

Appearance offers **ripple**, **Liquid splash**, and **Classic search**. The prior
liquid splash artwork and classic search preset remain available. Retired Ripple
rings stays unavailable and migrates to the current default; its old alias remains
only to reconcile upgrades safely. Selecting an icon still changes installed
launcher aliases rather than creating additional shortcuts. Cached launcher-owned
home tiles may require removing/re-adding the tile. This cannot change a Play Store
listing owned by another developer.

Run `node scripts/render-ripple-icon.cjs --check` with Sharp installed to verify
asset hashes, dimensions/alpha, adaptive references, shared native geometry and
the handle's alignment through the ripple center. Running without `--check`
exports the corrected native mark and its raster derivatives; it verifies that
saved prior presets retain their hashes. `launcher-assets.json` records the
current exports, prior preset hashes, handle geometry and exact transparent
reference's SHA-256. No runtime image processing runs.

## Historical liquid artwork — build 99

Build 99 tried the app owner's blue liquid ripple/search mark. The supplied reference and generated transparent foreground are preserved in `docs/icon-source/ripple-water-reference.png` and `docs/icon-source/ripple-water-cutout.png`. The foreground was padded for adaptive masks, with a separate navy background. Density fallbacks and listing images were generated at build-authoring time.

In build 99, Android 13+ themed icons and the Quick Settings tile used a simplified
vector rendition of the ripples, splash and two droplets. That historical
silhouette is now retained as `cts_splash_monochrome.xml` for the **Liquid splash**
preset; its colored layer is `cts_splash_foreground.xml`, backed by the preserved
`cts_water_foreground.png`. It is not an exact reproduction of the glossy artwork.
The current default `cts_launcher_monochrome.xml` and Quick Settings tile instead
use the new single-droplet, two-ring search mark. The current
`ripple-icon-preview.png` shows that new mark, not the historical splash.

The historical image export has been retained as the Liquid splash preset; the current exporter uses the new owner-supplied mark instead.

## Historical image edit provenance — liquid splash only

For the historical liquid artwork, the built-in image generator removed the
backing and produced the transparent cutout. That export is preserved as the
Liquid splash preset. It was generated using the following prompt; this edit was
not applied to the new build 126 PNG, which arrived with transparency already:

> Edit target: supplied app icon. Prepare a faithful transparent Android launcher foreground. Remove ONLY the white/gray surrounding canvas, its shadow and the entire dark navy rounded square backing. Preserve the glossy luminous electric-blue water ripple shaped like a magnifying-glass Q, the rising splash and exactly two floating droplets, at the same relative positions and proportions. Preserve all recognizable blue and white liquid highlights; no redesign, no added shapes or text. The dark spaces between ripples should be transparent. Output actual transparent alpha around the isolated blue liquid artwork with smooth edges. Keep generous transparent margins so the mark fits Android adaptive masks.

Actual masks and themed-icon support depend on the launcher. Physical Samsung launcher rendering remains to be checked on the user's device.

## Historical appearance choices — build 122

In build 122, Settings → Appearance → App icon offered **Liquid ripple** and
**Classic search**, without per-choice captions. Liquid ripple was the default;
Classic search used the prior open gradient search mark and white sparkle. Ripple
rings was no longer selectable: a saved retired choice migrated to the default
and its launcher alias was disabled. Both designs kept their adaptive artwork and
density fallbacks; the former Liquid ripple is now titled Liquid splash. Actual masks,
themed-icon availability and cache refresh remain launcher-controlled.

Switching changes launcher activity aliases with `DONT_KILL_APP`; `MainActivity`
remains enabled for explicit app intents and existing shortcuts. Android 13+
changes the current and retired alias states atomically. Older supported Android
versions enable the chosen alias before disabling the others, and the next main
launch reconciles an interrupted change. Choosing an icon does not change the
package, app data or signing identity, and cannot change the original developer's
Play Store listing. Preserved `fastlane` listing text is historical upstream copy
and must be updated before publishing Ripple.

Build 122 removed the separate **Add/update home screen icon** button. Selecting
a design changes the installed launcher alias and does not request a new shortcut.
Ripple can still update its own previously pinned shortcut. An older home tile
created or cached by the launcher may reference the permanently enabled target
Activity or an earlier alias; Android does not let Ripple retarget that
launcher-owned tile. If it retains the old icon, remove that tile and add Ripple
from the app drawer after changing the icon. Android Settings and other
package-level icon surfaces keep the manifest application icon.

## Historical appearance choices — build 101

In build 101, Settings → Appearance → App icon offered three release designs.
Liquid ripple was the default. Ripple rings used the cyan/blue concentric-ring
artwork from the build 97 source archive; Classic search used the open gradient
search ring and white sparkle from the Public 1.1 source archive. Their foreground
vectors, monochrome vectors and five density fallbacks were preserved byte-for-byte.
The liquid artwork and generation manifest were unchanged in that build. The
current asset hashes are recorded in `docs/launcher-assets.json`; the retired
Ripple rings preset is no longer offered by current settings.

Each choice has its own adaptive icon and Android 13 monochrome layer; the launcher supplies the icon mask and Material You colors. Switching changes launcher activity aliases only, with `DONT_KILL_APP`; the exported `MainActivity` remains enabled so explicit app intents and existing shortcuts retain their target. Android 13+ changes all three alias states atomically. Android 10–12 enables the selected alias first and then disables the others, so a process interruption can briefly leave two launcher entries; the next main-app launch reconciles that state. Launcher caches can delay the visible update. Choosing an icon does not change the package, app data or signing identity.

## Historical obsolete artwork cleanup — build 115

Build 115 removed the original promotional banner and eight phone screenshots
from fastlane; they depict the retired app and must not be reused for ripple.
The listing icon remains at `fastlane/metadata/android/en-US/images/icon.png`,
and now uses the corrected build 128 mark; its former duplicate under app/src/main was removed.
Unused legacy drawable artwork and five unreferenced mipmap foreground images
were also removed. Referenced adaptive layers, density fallback thumbnails and
source artwork were retained. No user photos or saved analysis were part of that
cleanup.
