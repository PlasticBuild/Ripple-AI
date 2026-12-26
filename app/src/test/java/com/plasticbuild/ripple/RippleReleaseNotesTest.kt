package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RippleReleaseNotesTest {
    private val preferences get() = RippleReleaseNotes.preferences(RuntimeEnvironment.getApplication())
    @Before fun reset() { preferences.edit().clear().commit() }

    @Test fun viewingAnUpdateDoesNotAcknowledgeIt() {
        assertTrue(RippleReleaseNotes.pending(preferences,128))
        assertTrue(RippleReleaseNotes.pending(preferences,128))
        assertFalse(preferences.contains(RippleReleaseNotes.SEEN_KEY))
    }
    @Test fun dismissalPersistsAcrossHostsAndNewerBuildShowsAgain() {
        RippleReleaseNotes.acknowledge(preferences,128)
        assertFalse(RippleReleaseNotes.pending(RippleReleaseNotes.preferences(RuntimeEnvironment.getApplication()),128))
        assertTrue(RippleReleaseNotes.pending(preferences,129))
    }
    @Test fun olderBuildCannotRegressTheAcknowledgement() {
        RippleReleaseNotes.acknowledge(preferences,129)
        RippleReleaseNotes.acknowledge(preferences,128)
        assertFalse(RippleReleaseNotes.pending(preferences,128))
        assertFalse(RippleReleaseNotes.pending(preferences,129))
        assertTrue(RippleReleaseNotes.pending(preferences,130))
    }
    @Test fun malformedSavedValueSafelyOffersTheCurrentUpdate() {
        preferences.edit().putString(RippleReleaseNotes.SEEN_KEY,"old").commit()
        assertTrue(RippleReleaseNotes.pending(preferences,128))
        RippleReleaseNotes.acknowledge(preferences,128)
        assertFalse(RippleReleaseNotes.pending(preferences,128))
    }
    @Test fun notesPreserveBundledOrderAndParagraphs() {
        val notes = RippleReleaseNotes.parse("""[{"title":"Beta Build 128","body":"First\nSecond"},{"title":"Beta Build 127","body":"Earlier"}]""")
        assertEquals(listOf("Beta Build 128","Beta Build 127"),notes.map { it.title })
        assertEquals("First\nSecond",notes.first().body)
        assertEquals(notes.first().title,notes.first().originalTitle)
        assertNull(notes.first().versionCode)
        assertTrue(notes.all { it.previousReleases.isEmpty() })
    }
    @Test fun catalogSkipsUnreleasedBuild55AndRetainsEveryPublishedOriginalTitle() {
        val notes = RippleReleaseNotes.load(RuntimeEnvironment.getApplication())
        assertEquals(83,notes.size)
        assertEquals(listOf("Build 84", "Build 83", "Build 82", "Build 81", "Build 80", "Build 79", "Build 78", "Build 77", "Build 76", "Build 75", "Build 74", "Build 73", "Build 72", "Build 71", "Build 70", "Build 69", "Build 68", "Build 67", "Build 66", "Build 65", "Build 64", "Build 63", "Build 62", "Build 61", "Build 60", "Build 59", "Build 58", "Build 57", "Build 56") + (54 downTo 1).map { "Build $it" },notes.map { it.title })
        assertEquals(notes.size,notes.map { it.title }.toSet().size)
        assertTrue(notes.all { it.originalTitle.isNotBlank() && it.body.isNotBlank() })
        assertEquals("Build ${BuildConfig.VERSION_CODE}",notes.first().originalTitle)
        assertEquals("CTSPublicVersion1 vibration controls",notes.last().originalTitle)
        val catalogVersions = listOf(BuildConfig.VERSION_CODE,223,222,221,220,219,218,217,216,209,208,207,206,205,204,194,193,192,188,179,167,161,142,138,137,135,134,133,132,130,129)
        assertEquals(catalogVersions,notes.mapNotNull { it.versionCode })
        catalogVersions.forEachIndexed { index, version ->
            assertSame(notes[index],RippleReleaseNotes.forVersion(notes,version))
        }
        val publishedVersions = listOf(BuildConfig.VERSION_CODE,224,223,222,221,220,219,218,217,216,215,214,213,212,211,210,209,208,207,206,205,204,203,202,201,200,198,197,196,195,194,193,192,191,190,189,188,179,178,177,176,175,174,173,172,171,170,169,168,167,166,165,164,163,162,161,160,159,158,157,155,154,153,152,151,148,147,146,145,144,143,142,141,140,139,138,137,135,134,133,132,130,129)
        assertEquals(publishedVersions,notes.flatMap { listOfNotNull(it.versionCode) + it.previousReleases.map { release -> release.versionCode } })
        assertEquals(publishedVersions.size,publishedVersions.toSet().size)
        publishedVersions.forEach { version ->
            assertEquals(version,RippleReleaseNotes.forVersion(notes,version)!!.versionCode)
        }
        assertNull(RippleReleaseNotes.forVersion(notes,131))
        assertNull(RippleReleaseNotes.forVersion(notes,53))
        assertNull(RippleReleaseNotes.forVersion(notes,55))
    }
    @Test fun installedReleaseAlwaysHasExactAndroidVersionMetadata() {
        val notes = RippleReleaseNotes.load(RuntimeEnvironment.getApplication())
        val current = RippleReleaseNotes.forVersion(notes,BuildConfig.VERSION_CODE)
        assertNotNull("The installed release must have a What's New entry",current)
        current!!
        assertEquals(BuildConfig.VERSION_NAME,current.title)
        assertEquals(BuildConfig.VERSION_CODE,current.versionCode)
        assertEquals("Build ${BuildConfig.VERSION_CODE}",current.originalTitle)
        assertTrue(current.body.contains("Copy and translate"))
        assertTrue(RippleReleaseNotes.forVersion(notes,223)!!.body.contains("Circle to Search and online images"))
        assertTrue(RippleReleaseNotes.forVersion(notes,222)!!.body.contains("Assistant and Circle to Search"))
        assertTrue(RippleReleaseNotes.forVersion(notes,221)!!.body.contains("Assistant and online search"))
        assertTrue(RippleReleaseNotes.forVersion(notes,219)!!.body.contains("Fusion and Studio"))
        assertTrue(RippleReleaseNotes.forVersion(notes,218)!!.body.contains("Ripple Studio"))
        assertTrue(RippleReleaseNotes.forVersion(notes,217)!!.body.contains("Online image fixes"))
        assertEquals(listOf(RippleReleaseMetadata("Build 224", 224)),current.previousReleases)
        assertEquals("Build 84",RippleReleaseNotes.forVersion(notes,224)!!.title)
        assertTrue(current.body.contains("Ghost mode"))
        assertTrue(current.body.contains("tracking numbers"))
        val retained76 = RippleReleaseNotes.forVersion(notes,216)!!
        assertTrue(retained76.body.contains("Local model benchmark"))
        assertTrue(retained76.body.contains("sampled memory"))
        assertTrue(retained76.body.contains("Bonsai 2 coordinator"))
        assertTrue(retained76.body.contains("No chats are read or replayed"))
        assertTrue(retained76.body.contains("Circle to Search routing"))
        assertTrue(retained76.body.contains("Battery attribution"))
        assertTrue(retained76.body.contains("OCR and selected-text routing"))
        assertTrue(retained76.body.contains("Local AI online knowledge"))
        assertEquals(listOf(215,214,213,212,211,210).map { RippleReleaseMetadata("Build $it", it) },retained76.previousReleases)
        val retained75 = RippleReleaseNotes.forVersion(notes,209)!!
        assertEquals("Build 75",retained75.title)
        assertEquals("Build 209",retained75.originalTitle)
        assertEquals(209,retained75.versionCode)
        assertTrue(retained75.body.contains("LFM3 VL 2B Q8"))
        assertTrue(retained75.body.contains("Show optional models"))
        val retained73 = RippleReleaseNotes.forVersion(notes,207)!!
        assertEquals("Build 73",retained73.title)
        assertEquals("Build 207",retained73.originalTitle)
        assertEquals(207,retained73.versionCode)
        assertTrue(retained73.body.contains("LFM3 VL 2B"))
        assertTrue(retained73.body.contains("MiniCPM5"))
        assertTrue(retained73.body.contains("encrypted envelope"))
        assertEquals(emptyList<RippleReleaseMetadata>(),retained73.previousReleases)
        val retained72 = RippleReleaseNotes.forVersion(notes,206)!!
        assertEquals("Build 72",retained72.title)
        assertEquals("Build 206",retained72.originalTitle)
        assertEquals(206,retained72.versionCode)
        assertTrue(retained72.body.contains("Keep linked names and places"))
        assertTrue(retained72.body.contains("Chat behavior submenu"))
        assertEquals(emptyList<RippleReleaseMetadata>(),retained72.previousReleases)
        val retained71 = RippleReleaseNotes.forVersion(notes,205)!!
        assertEquals("Build 71",retained71.title)
        assertEquals("Build 205",retained71.originalTitle)
        assertEquals(205,retained71.versionCode)
        assertTrue(retained71.body.contains("Document tool pack"))
        assertTrue(retained71.body.contains("two-pane Settings"))
        assertTrue(retained71.body.contains("per-token sampler allocation"))
        assertEquals(emptyList<RippleReleaseMetadata>(),retained71.previousReleases)
        val retained70 = RippleReleaseNotes.forVersion(notes,204)!!
        assertEquals("Build 70",retained70.title)
        assertEquals("Build 204",retained70.originalTitle)
        assertEquals(204,retained70.versionCode)
        assertTrue(retained70.body.contains("Graphite"))
        assertTrue(retained70.body.contains("Paper"))
        assertTrue(retained70.body.contains("Recheck"))
        assertTrue(retained70.body.contains("without automatically sending a message again"))
        assertTrue(retained70.body.contains("requested retry time"))
        assertEquals(listOf(203,202,201,200,198,197,196,195).map { RippleReleaseMetadata("Build $it",it) },retained70.previousReleases)
        val retained69 = RippleReleaseNotes.forVersion(notes,194)!!
        assertEquals("Build 69",retained69.title)
        assertEquals("Build 194",retained69.originalTitle)
        assertEquals(194,retained69.versionCode)
        assertTrue(retained69.body.contains("Find on screen while selecting an image"))
        assertTrue(retained69.body.contains("without resending the photo"))
        val retained68 = RippleReleaseNotes.forVersion(notes,193)!!
        assertEquals("Build 68",retained68.title)
        assertEquals("Build 193",retained68.originalTitle)
        assertEquals(193,retained68.versionCode)
        assertTrue(retained68.body.contains("Swipe capture controls"))
        assertTrue(retained68.body.contains("LOCUS NPU Find on screen"))
        val retained67 = RippleReleaseNotes.forVersion(notes,192)!!
        assertEquals("Build 67",retained67.title)
        assertTrue(retained67.body.contains("hidden verification widgets"))
        assertTrue(retained67.body.contains("Swipe the Circle to Search, Copy text and Translate toolbars and selection bubbles"))
        assertTrue(retained67.body.contains("remove the visible move arrows"))
        assertTrue(retained67.body.contains("Slide toolbars and selection bubbles smoothly"))
        assertTrue(retained67.body.contains("drafts and queued messages"))
        val retained66 = RippleReleaseNotes.forVersion(notes,188)!!
        assertEquals("Build 66",retained66.title)
        assertEquals("Build 188",retained66.originalTitle)
        assertTrue(retained66.body.contains("configured AI connections"))
        assertTrue(retained66.body.contains("response-stream processing"))
        assertEquals(listOf(RippleReleaseMetadata("Build 191",191), RippleReleaseMetadata("Build 190",190), RippleReleaseMetadata("Build 189",189)), retained67.previousReleases)
        val combined = RippleReleaseNotes.forVersion(notes,179)!!
        // Build 64.1 is combined into Build 65; published Build 64 stays historical.
        assertEquals("Build 65",combined.title)
        assertEquals(179,combined.versionCode)
        assertEquals("Build 179",combined.originalTitle)
        assertTrue(combined.body.contains("original Circle to Search selection"))
        assertTrue(combined.body.contains("instead of searching those words literally"))
        assertTrue(combined.body.contains("Recognize likely equations automatically"))
        assertTrue(combined.body.contains("Hide optional advanced capture tools by default"))
        val mergedReleases = listOf(RippleReleaseMetadata("Build 178",178),RippleReleaseMetadata("Build 177",177),RippleReleaseMetadata("Build 176",176),RippleReleaseMetadata("Build 175",175),RippleReleaseMetadata("Build 174",174),RippleReleaseMetadata("Build 173",173),RippleReleaseMetadata("Build 172",172),RippleReleaseMetadata("Build 171",171),RippleReleaseMetadata("Build 170",170),
            RippleReleaseMetadata("Build 169",169),RippleReleaseMetadata("Build 168",168))
        assertEquals(mergedReleases,combined.previousReleases)
        for (metadata in mergedReleases) {
            val copying = RippleReleaseNotes.forVersion(notes,metadata.versionCode)!!
            assertEquals("Build 65",copying.title)
            assertEquals(metadata.originalTitle,copying.originalTitle)
            assertEquals(metadata.versionCode,copying.versionCode)
            assertEquals(combined.body,copying.body)
            assertEquals(mergedReleases,copying.previousReleases)
        }
        val published = RippleReleaseNotes.forVersion(notes,167)!!
        assertEquals("Build 64",published.title)
        assertFalse(published.body.contains("automatically when copying a selection"))
        assertTrue(published.body.contains("Show one selected-image Share button"))
        assertTrue(published.body.contains("Align Collapse and Close"))
        assertTrue(published.body.contains("Separate agent choice"))
        assertTrue(published.body.contains("manual count-only diagnostics"))
        assertTrue(published.body.contains("Try Google Images for explicit photo requests"))
        assertTrue(published.body.contains("Google Images reference photos with source links"))
        assertTrue(published.body.contains("readable in light and dark themes"))
    }
    @Test fun currentNoteUsesAndroidMetadataRatherThanItsPublicCatalogNumber() {
        val notes = RippleReleaseNotes.parse("""[
            {"title":"Build 129","originalTitle":"Old archive label","body":"Wrong release"},
            {"title":"Build 53","originalTitle":"Build 129","versionCode":129,"body":"Current release"}
        ]""")
        assertSame(notes[1],RippleReleaseNotes.forVersion(notes,129))
        assertEquals("Build 129",notes[1].originalTitle)
        assertEquals(129,notes[1].versionCode)
        assertNull(RippleReleaseNotes.forVersion(notes,53))
    }
    @Test fun archiveHeadingsKeepCaseInsensitiveReleaseCandidateSuffixes() {
        assertEquals("Build 62 RC2",RippleReleaseNotes.archiveTitle("Build 62 RC2"))
        assertEquals("Build 62 RC1",RippleReleaseNotes.archiveTitle("beta BUILD62 rC 1"))
        assertEquals("Build 62 RC2",RippleReleaseNotes.archiveTitle("build62rc2"))
        assertEquals("Build 60",RippleReleaseNotes.archiveTitle("Beta Build 60"))
        assertEquals("Maintenance",RippleReleaseNotes.archiveTitle("Maintenance"))
    }
    @Test fun decimalHeadingsStillParseWhileMergedAliasesUseBuild65() {
        assertEquals("Build 64.1",RippleReleaseNotes.archiveTitle("Build 64.1"))
        assertEquals("Build 64.1 RC2",RippleReleaseNotes.archiveTitle("beta BUILD64.1 rc 2"))
        val note = RippleReleaseNotes.forVersion(RippleReleaseNotes.load(RuntimeEnvironment.getApplication()),168)!!
        assertEquals("Build 65",note.title)
        assertEquals("Build 65 fixes this; Build 167 and Build 64 remain historical.",
            RippleReleaseNotes.displayBody(note.copy(body="Build 168 fixes this; Build 167 and Build 64 remain historical.")))
    }
    @Test fun consolidatedBuildBodiesNormalizeOnlyTheirOwnAndroidMetadata() {
        val notes = RippleReleaseNotes.load(RuntimeEnvironment.getApplication())
        val current = RippleReleaseNotes.forVersion(notes,142)!!
        val archivedBody = current.body
        for (code in listOf(142,141,140,139)) {
            val release = RippleReleaseNotes.forVersion(notes,code)!!
            assertEquals("Build 62",release.title)
            assertEquals("Build $code",release.originalTitle)
            assertEquals(code,release.versionCode)
            assertEquals(archivedBody,release.body)
            assertEquals(archivedBody,RippleReleaseNotes.displayBody(release))
            val fixture = release.copy(body = "Build $code fixes this. See Build 138 and Build${code}.1.")
            assertEquals("Build 62 fixes this. See Build 138 and Build${code}.1.",RippleReleaseNotes.displayBody(fixture))
        }
        assertEquals(archivedBody,current.body)
        assertEquals("Build ${142}",current.originalTitle)
        assertEquals(142,current.versionCode)
    }
    @Test fun oneBuild62HeadingKeepsAllHistoricalReleasesAsExactMetadataCopies() {
        val notes = RippleReleaseNotes.load(RuntimeEnvironment.getApplication())
        val current = RippleReleaseNotes.forVersion(notes,142)!!
        assertEquals(1,notes.count { RippleReleaseNotes.archiveTitle(it.title) == "Build 62" })
        assertEquals(listOf(RippleReleaseMetadata("Build 141",141),RippleReleaseMetadata("Build 140",140),RippleReleaseMetadata("Build 139",139)),current.previousReleases)
        for (code in listOf(141,140,139)) {
            val previous = RippleReleaseNotes.forVersion(notes,code)!!
            assertNotSame(current,previous)
            assertEquals("Build $code",previous.originalTitle)
            assertEquals(code,previous.versionCode)
            assertEquals(current.title,previous.title)
            assertEquals(current.body,previous.body)
        }
        assertSame(notes.single { it.title == "Build 62" },current)
        assertEquals("Build ${142}",current.originalTitle)
        assertEquals(142,current.versionCode)
    }
    @Test fun exactReleaseRowTakesPrecedenceOverAnEarlierHistoricalAlias() {
        val notes = RippleReleaseNotes.parse("""[
            {"title":"Build 62","originalTitle":"Build 141","versionCode":141,"body":"Current",
             "previousReleases":[{"originalTitle":"Build 140","versionCode":140},{"originalTitle":"Build 139","versionCode":139}]},
            {"title":"Explicit older row","originalTitle":"Exact Build 140","versionCode":140,"body":"Exact"}
        ]""")
        assertSame(notes[0],RippleReleaseNotes.forVersion(notes,141))
        assertSame(notes[1],RippleReleaseNotes.forVersion(notes,140))
        val previous = RippleReleaseNotes.forVersion(notes,139)!!
        assertNotSame(notes[0],previous)
        assertEquals("Build 139",previous.originalTitle)
        assertEquals(139,previous.versionCode)
        assertNull(RippleReleaseNotes.forVersion(notes,62))
    }
    @Test fun consolidatedNoteRetainsBothFeatureSetsAndCurrentSharpCapturePolicy() {
        val note = RippleReleaseNotes.forVersion(RippleReleaseNotes.load(RuntimeEnvironment.getApplication()),142)!!
        for (feature in listOf("Assistant replies","screen-area capture","Text & translation","Ghost","Copy Text",
                "Brave","Lumo","Google","Block known telemetry","Settings","JJ","Venmo","Blur","Automatic",
                "Off/manual","manual area or full-screen save","retention","Gemma","RAM preparation","same warm model")) {
            assertTrue("Missing retained feature: $feature",note.body.contains(feature))
        }
        assertTrue(note.body.contains("Capture-panel blur works in Battery Saver"))
        assertTrue(note.body.contains("keeps a selected area on automatic close"))
        assertTrue(note.body.contains("full captures, selections, Copy Text, Translate and the summoned assistant stay sharp"))
        assertTrue(note.body.contains("bounded glass controls, panels and dialogs"))
        assertFalse(note.body.contains("captured-screen surfaces"))
        assertTrue(note.body.contains("broader NPU compatibility and device performance gains are not established"))
    }
    @Test fun actualHistoricalBuild42UsesItsOwnCatalogLabelWithoutRewritingStoredNotes() {
        val note = RippleReleaseNotes.load(RuntimeEnvironment.getApplication()).single { it.title == "Build 42" }
        val originalBody = note.body
        assertEquals("Build 118",note.originalTitle)
        assertNull(note.versionCode)
        val shown = RippleReleaseNotes.displayBody(note)
        assertTrue(shown.startsWith("• Assistant mode keeps the composer"))
        assertTrue(shown.contains("Build 42 emulator checks"))
        assertFalse(Regex("\\bbuild\\s*118\\b",RegexOption.IGNORE_CASE).containsMatchIn(shown))
        assertEquals(originalBody,note.body)
        assertTrue(note.body.contains("• Build 118 emulator checks"))
    }
    @Test fun actualLegacyArtifactSelfLabelsUseTheSameVisibleBuildNumber() {
        val note = RippleReleaseNotes.load(RuntimeEnvironment.getApplication()).single { it.title == "Build 15" }
        val shown = RippleReleaseNotes.displayBody(note)
        assertTrue(shown.contains("Build 15.apk and Build 15 Source.zip"))
        assertTrue(note.body.contains("CTSVersion28.3.apk and CTSVersion28.3 Source.zip"))
        assertEquals("CTSVersion28.3",note.originalTitle)
    }
    @Test fun ownAndroidCodeNormalizesButOtherBuildsAndOrdinaryNumbersStayExact() {
        val note = RippleReleaseNote("Build 59",
            "Build 135 improves this. build135 also fixes it. See Build 134 and Build 60; download 135 MB.",
            "Preview 135",135)
        assertEquals("Build 59 improves this. Build 59 also fixes it. See Build 134 and Build 60; download 135 MB.",
            RippleReleaseNotes.displayBody(note))
    }
    @Test fun longerIdentifiersAndDecimalVersionsAreNotPartiallyRewritten() {
        val note = RippleReleaseNote("Build 59",
            "Build 1350, Build135.1, Build 135x, preBuild135, Build135_suffix; Build 135.",
            "Build 135",135)
        assertEquals("Build 1350, Build135.1, Build 135x, preBuild135, Build135_suffix; Build 59.",
            RippleReleaseNotes.displayBody(note))
    }
    @Test fun exactNumericLegacyTitleIsCaseInsensitiveButKeepsLongerVersionsAndPrefixes() {
        val note = RippleReleaseNote("Build 15",
            "ctsVERSION28.3.apk; CTSVersion28.30, CTSVersion28.3.1, MyCTSVersion28.3; CTSVersion28.3.",
            "CTSVersion28.3")
        assertEquals("Build 15.apk; CTSVersion28.30, CTSVersion28.3.1, MyCTSVersion28.3; Build 15.",
            RippleReleaseNotes.displayBody(note))
    }
    @Test fun onlyACompleteNumericBuildHeadingInfersCompactSelfReferences() {
        val numeric = RippleReleaseNote("Build 42","build118 and Beta Build 118.","Beta Build 118")
        assertEquals("Build 42 and Build 42.",RippleReleaseNotes.displayBody(numeric))
        val descriptive = RippleReleaseNote("Build 28","Build104 remains a separate historical reference.",
            "Build 104 Maps and overlay rendering")
        assertEquals(descriptive.body,RippleReleaseNotes.displayBody(descriptive))
    }
    @Test fun actualHistoricalCrossBuildReferencesRemainUnchanged() {
        val note = RippleReleaseNotes.load(RuntimeEnvironment.getApplication()).single { it.title == "Build 19" }
        assertTrue(note.body.contains("Build 95"))
        assertTrue(note.body.contains("Build 94"))
        assertEquals(note.body,RippleReleaseNotes.displayBody(note))
    }
    @Test fun nonnumericTitlesAndParagraphFormattingAreNotRewritten() {
        val note = RippleReleaseNote("Build 7","Maintenance\n\nBuild 6 used 300 characters.\r\nKeep this.","Maintenance")
        assertEquals(note.body,RippleReleaseNotes.displayBody(note))
        val beta = RippleReleaseNote("Beta Build 60","BUILD 137\n\nFixes\nNext paragraph.","Build 137",137)
        assertEquals("Build 60\n\nFixes\nNext paragraph.",RippleReleaseNotes.displayBody(beta))
    }
    @Test fun legacyFallbackOnlyMatchesAnUnrenumberedLiteralBuildTitle() {
        val legacy = RippleReleaseNotes.parse("""[
            {"title":"Preview Build 128 notes","body":"Unrelated heading"},
            {"title":"Beta Build 128","body":"Legacy release"},
            {"title":"Build 127","originalTitle":"Build 200","body":"Renumbered release"}
        ]""")
        assertSame(legacy[1],RippleReleaseNotes.forVersion(legacy,128))
        assertNull(RippleReleaseNotes.forVersion(legacy,127))
        assertNull(RippleReleaseNotes.forVersion(legacy,130))
    }
}
