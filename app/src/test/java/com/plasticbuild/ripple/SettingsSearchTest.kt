package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class SettingsSearchTest {
    @Test fun reliabilityQueriesResolveThePublicStatusPanelWhileTypingAndAfterFiltering() {
        val expected = SettingControlTarget("reliability", "status")
        val entry = SettingsSearch.entries.single { it.id == "reliability" }
        assertEquals(expected, SettingsInlineResults.target(entry))
        assertFalse(SettingsSearch.isDeveloperCategory(entry.category))
        for (query in listOf("rel", "reli", "reliability", "agent status", "connectivity")) {
            for (developer in listOf(false, true)) {
                for (imageGenerationVisible in listOf(false, true)) {
                    // Follow SettingsIndex's actual search, visibility filtering and grouping path.
                    val matches = SettingsSearch.find(query, includeSetup = false,
                        includeImageGeneration = imageGenerationVisible).filterNot {
                        it.category == "preferences" || !developer && SettingsSearch.isDeveloperCategory(it.category)
                    }
                    assertTrue("Status entry missing for $query (developer=$developer)",
                        matches.any { it.id == "reliability" })
                    val group = SettingsInlineResults.groups(matches).single { it.target == expected }
                    assertEquals(listOf("reliability"), group.matches.map { it.id })
                }
            }
        }
    }

    @Test fun backupsAreAnOrdinaryAboutSubmenuAndOldDeveloperLinksRedirectBeforeLocking() {
        val entry = SettingsSearch.entries.single { it.id == "backups" }
        val target = SettingControlTarget("backups", "backups")
        assertEquals("backups", entry.category)
        assertFalse(SettingsSearch.isDeveloperCategory(entry.category))
        assertEquals(target, SettingsInlineResults.target(entry))
        assertEquals(target, SettingsInlineResults.target(entry.copy(category = "developer")))
        assertEquals(target, SettingsInlineResults.target(entry.copy(category = "about")))
        assertEquals("backups", SettingsSearch.destinationCategory("developer", "backups"))
        assertEquals("backups", SettingsSearch.destinationCategory("about", "backups"))
        for (query in listOf("backup restore", "export history", "import settings")) {
            val matches = SettingsSearch.find(query)
            assertTrue(query, matches.any { it.id == "backups" && it.category == "backups" })
            val group = SettingsInlineResults.groups(matches).single { it.target == target }
            assertTrue(query, group.matches.any { it.id == "backups" })
        }
    }

    @Test fun copyTextScreenshotSavingIsSearchableAlongsideIndependentCaptureAndTranslationSettings() {
        val entry = SettingsSearch.find("copy text screenshot saving").single { it.id == "copytext_snapshot" }
        assertEquals("storage", entry.category)
        assertEquals("storage", entry.section)
        assertTrue(entry.detail.contains("Off by default"))
        assertTrue(SettingsSearch.find("automatic capture saving").any { it.id == "capturesaving" })
        assertEquals("storage", SettingsSearch.entries.single { it.id == "translated_destination" }.category)
    }

    @Test fun thinkingDefaultAndAutoScrollAreOrdinarySearchableSettings() {
        for (query in listOf("thinking", "thinking default", "saved thinking")) {
            val entry = SettingsSearch.find(query).single { it.id == "thinkingdefault" }
            assertEquals("chatbehavior", entry.category)
            assertEquals("thinkingdefault", entry.section)
            assertFalse(SettingsSearch.isDeveloperCategory(entry.category))
            assertEquals(SettingControlTarget("chatbehavior", "thinkingdefault"), SettingsInlineResults.target(entry))
        }
        for (query in listOf("scroll", "auto scroll", "autoscroll", "follow replies")) {
            val entry = SettingsSearch.find(query).single { it.id == "chatautofollow" }
            assertEquals("overlayfx", entry.category)
            assertEquals("chatautofollow", entry.section)
            assertFalse(SettingsSearch.isDeveloperCategory(entry.category))
            assertEquals(SettingControlTarget("overlayfx", "chatautofollow"), SettingsInlineResults.target(entry))
        }
    }

    @Test fun manualCaptureSavingAndRetentionHaveSeparateSearchEntries() {
        for (query in listOf("manual capture saving", "automatic capture saving")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == "capturesaving" && it.category == "storage" })
        }
        assertEquals("snapshots", SettingsSearch.find("snapshot retention").first().id)
    }

    @Test fun amoledAndOledSearchKeepTheSameAppearanceControl() {
        val entry = SettingsSearch.entries.single { it.id == "oledblack" }
        assertEquals("AMOLED black", entry.title)
        assertEquals("appearance", entry.category)
        assertEquals("theme", entry.section)
        for (query in listOf("AMOLED black", "OLED black", "pure black")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == entry.id })
        }
    }

    @Test fun pdfRecognitionOpensItsIndependentAiToolsControl() {
        for (query in listOf("PDF OCR engine", "PDF Tesseract", "searchable PDF", "PDF screen recognition")) {
            assertTrue(query, SettingsSearch.find(query).any {
                it.id == "pdfocr" && it.category == "tools" && it.section == "pdfocr"
            })
        }
        assertEquals("languages", SettingsSearch.entries.single { it.id == "ocr" }.category)
    }
    @Test fun browserControlsAndAssistantWebSourcesOpenSearchAndBrowser() {
        for (id in listOf("browsercookies", "clearbrowsercookies", "adblock", "adblockretry")) {
            val entry = SettingsSearch.entries.single { it.id == id }
            assertEquals("search", entry.category)
            assertEquals("browserprivacy", entry.section)
            assertTrue(entry.title, SettingsSearch.find(entry.title).any { it.id == id })
        }
        for (id in listOf("onlinesources", "googlesources", "bravesources", "duckduckgosources", "braveaisources")) {
            val entry = SettingsSearch.entries.single { it.id == id }
            assertEquals("search", entry.category)
            assertEquals("sources", entry.section)
        }
        assertFalse("Retired source must not return as a settings control", SettingsSearch.entries.any { it.id == "searxngsources" })
        assertTrue(SettingsSearch.find("Local AI online sources").any { it.id == "onlinesources" })
    }
    @Test fun persistentGhostIsAChatBehaviorSettingWithOldLinksRedirected() {
        for (query in listOf("Keep Ghost mode on", "Ghost restart", "persistent private chat")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == "keepghost" && it.category == "chatbehavior" && it.section == "keepghost" })
        }
        assertFalse(SettingsSearch.isDeveloperCategory("chatbehavior"))
        assertEquals("chatbehavior", SettingsSearch.destinationCategory("developer", "keepghost"))
        assertEquals("assistant", SettingsSearch.destinationCategory("developerprivacy", "keepghost"))
    }

    @Test fun build60SettingsMovesKeepSearchRoutes() {
        // Item 4: Hey Ripple is an experimental Developer option.
        val wake = SettingsSearch.find("Hey Ripple").first { it.id == "wakeword" }
        assertEquals("developerexperimental", wake.category); assertEquals("wakeword", wake.section)
        assertTrue(SettingsSearch.isDeveloperCategory(wake.category))
        // Item 7: the document pack is installed from AI tools; old developer links follow it.
        val pack = SettingsSearch.entries.single { it.id == "documentpack" }
        assertEquals("tools", pack.category); assertEquals("documentpack", pack.section)
        assertEquals("tools", SettingsSearch.destinationCategory("developercompatibility", "documentpack"))
        assertEquals("tools", SettingsSearch.destinationCategory("developer", "documentpack"))
        // Item 14: repository configuration is Developer-only; normal update controls stay in About.
        assertEquals("about", SettingsSearch.find("App updates").first { it.id == "appupdates" }.category)
        val repository = SettingsSearch.entries.single { it.id == "updaterepository" }
        assertEquals("developercompatibility", repository.category)
        assertTrue(SettingsSearch.isDeveloperCategory(repository.category))
        // Items 6 and 11: no former developer subgroup remains a locked developer category.
        assertFalse(SettingsSearch.isDeveloperCategory("developereffects"))
        assertFalse(SettingsSearch.isDeveloperCategory("developerprivacy"))
        assertTrue(SettingsSearch.entries.none { it.category in setOf("developereffects", "developerprivacy") })
    }
    @Test fun conversionFallbackHasAnExactAiToolsSectionAndSearchAliases() {
        for (query in listOf("online conversion fallback", "vertd", "conversion server", "video conversion")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == "conversionfallback" && it.category == "tools" && it.section == "conversionfallback" })
        }
    }
    @Test fun appIconSearchAndNavigationLabelsOpenAppearance() {
        listOf("app icon", "logo", "launcher", "previous icon", "material you", "appearance theme").forEach {
            assertTrue(it, SettingsSearch.find(it).any { result -> result.id == "appicon" && result.category == "appearance" })
        }
        assertEquals("appearance", SettingsSearch.find("navigation labels").first().category)
    }
    @Test fun completedSetupIsExcludedWithoutHidingOtherSettings() {
        assertEquals("setup", SettingsSearch.find("preference setup").single().id)
        assertTrue(SettingsSearch.find("preference setup", includeSetup = false).isEmpty())
        assertEquals("voice", SettingsSearch.find("voice pitch", includeSetup = false).first().id)
    }
    @Test fun findsControlsMissingFromCategoryNames() {
        mapOf("vibration" to "vibration", "voice pitch" to "voice", "download all" to "models",
            "preloading" to "preload", "stop local ai" to "kill",
            "snapshot retention" to "snapshots").forEach { (query, id) ->
            assertEquals(query, id, SettingsSearch.find(query).first().id)
        }
    }
    @Test fun googleFindsBothSearchEnginesAndApprovedSourceLookup() {
        val ids = SettingsSearch.find("google").map { it.id }
        assertTrue(ids.contains("engines")); assertTrue(ids.contains("googlesources"))
    }
    @Test fun wordOrderAndCommonLanguageDoNotHideResults() {
        assertEquals("voice", SettingsSearch.find("how do I change the voice pitch").first().id)
        assertEquals("lumoprompt", SettingsSearch.find("prompt lumo").first().id)
        assertEquals("voice", SettingsSearch.find("PÍTCH VOICE").first().id)
    }
    @Test fun limitedTyposAndPrefixesAreSupported() {
        assertEquals("vibration", SettingsSearch.find("vibraton").first().id)
        assertEquals("voice", SettingsSearch.find("vioce pitch").first().id)
        assertEquals("preload", SettingsSearch.find("preloa").first().id)
    }
    @Test fun separateQueriesRequireAllWordsAndEmptyOrNonsenseDoesNotMatchEverything() {
        listOf("", "   ", "settings", "zxqvpl", "voice vibration").forEach { assertTrue(it, SettingsSearch.find(it).isEmpty()) }
    }
    @Test fun entriesHaveUniqueIdsAndTargets() {
        assertEquals(SettingsSearch.entries.size, SettingsSearch.entries.map { it.id }.distinct().size)
        assertTrue(SettingsSearch.entries.all { it.category.isNotBlank() && (it.section.isNotBlank() || it.category == "preferences") })
        assertEquals(SettingsSearch.find("local"), SettingsSearch.find("local"))
    }
    @Test fun mapAndLocationControlsAreVisibleInTheirOwnSettingsCategory() {
        for (query in listOf("gps", "location permission", "maps app", "nearby places")) {
            assertTrue(query, SettingsSearch.find(query).any { it.category == "maps" })
        }
    }
    @Test fun multiModelCooperationAndLocalFusionHaveDistinctSettingsTargets() {
        listOf("multi model", "multimodel", "assistant help").forEach { query ->
            assertEquals(query, "help", SettingsSearch.find(query).first().id)
        }
        val fusion = SettingsSearch.find("fusion").first()
        assertEquals("models", fusion.section)
        assertTrue(fusion.detail.contains("local models only"))
    }
    @Test fun editableAiPromptsHaveTheirOwnCategoryAndKeepLegacySearchLinks() {
        val voice = SettingsSearch.find("voice assistant prompt").first()
        assertEquals("prompts", voice.category); assertEquals("voiceprompt", voice.section)
        val visual = SettingsSearch.find("screen visual search prompt").first()
        assertEquals("prompts", visual.category); assertEquals("visualprompt", visual.section)
        listOf("prompt lumo" to "lumoprompt", "local ai prompt" to "localprompt").forEach { (query, target) ->
            val result = SettingsSearch.find(query).first()
            assertEquals("prompts", result.category); assertEquals(target, result.section)
        }
        assertEquals("lumo", SettingsSearch.find("prepare other search engines").first().category)
    }

    @Test fun optionalLargerModelsAreDiscoverableWithoutHidingStandardDownloads() {
        for (query in listOf("high quality", "max quality", "LFM 3B", "Qwen 4B", "download standard")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == "models" && it.category == "assistant" && it.section == "models" })
        }
        assertEquals("models", SettingsSearch.find("download all").first().id)
    }

    @Test fun manualSourcePatternUpdatesHaveTheirOwnDeveloperSettingsAnchor() {
        for (query in listOf("source-pattern updates", "update feed URL", "reset bundled patterns", "website matching rules")) {
            val target = SettingsSearch.find(query).first()
            assertEquals(query, "source_patterns", target.id)
            assertEquals("developer", target.category)
            assertEquals("patterns", target.section)
        }
        assertEquals("engines", SettingsSearch.find("search engines").first().id)
        assertEquals("ocr", SettingsSearch.find("recognition models").first().id)
    }

    @Test fun betaSettingsKeepBackgroundCompletionBatteryAndReleaseHistoryDiscoverable() {
        assertEquals("backgroundresponse", SettingsSearch.find("finish responses in background").first().id)
        assertEquals("battery", SettingsSearch.find("battery and runtime").first().category)
        assertEquals("patchnotes", SettingsSearch.find("patch notes").first().category)
        assertEquals("credits", SettingsSearch.find("credits and licenses").first().category)
        assertEquals("curvedpages", SettingsSearch.find("curved page transition").first().id)
    }


    @Test fun toolControlsMoveTogetherWithoutLosingTheirPreviousSearchTerms() {
        val targets = mapOf("pdfocr" to "pdfocr", "conversionfallback" to "conversionfallback",
            "localutilities" to "localutilities", "taskplans" to "taskplans", "imagesearch" to "imagesearch",
            "imagegeneration" to "imagegeneration")
        targets.forEach { (id, section) ->
            val entry = SettingsSearch.entries.single { it.id == id }
            assertEquals(id, "tools", entry.category)
            assertEquals(id, section, entry.section)
            assertTrue(id, SettingsSearch.find(entry.title, includeImageGeneration = true).any { it.id == id })
        }
        listOf("developer PDF OCR" to "pdfocr", "assistant conversion fallback" to "conversionfallback",
            "developer local utilities" to "localutilities", "search browser image search" to "imagesearch",
            "developer multi request plans" to "taskplans").forEach { (query, id) ->
            assertTrue(query, SettingsSearch.find(query).any { it.id == id && it.category == "tools" })
        }
        assertEquals("aitools", SettingsSearch.find("AI tools").first().id)
        assertTrue(SettingsSearch.find("sign annotate PDF").any { it.id == "documenttools" })
    }

    @Test fun oldToolDestinationsRedirectWithoutUnlockingOtherDeveloperControls() {
        mapOf("developer" to listOf("pdfocr", "localutilities", "taskplans"),
            "assistant" to listOf("conversionfallback", "imagegeneration"),
            "search" to listOf("imagesearch")).forEach { (category, sections) ->
            sections.forEach { assertEquals("tools", SettingsSearch.destinationCategory(category, it)) }
        }
        listOf("developer" to null,
            "assistant" to "models", "search" to "sources", "search" to "browserprivacy",
            "appearance" to "theme").forEach { (category, section) ->
            assertEquals(category, SettingsSearch.destinationCategory(category, section))
        }
    }

    @Test fun imageGeneratorSearchStillRequiresVisibilityAfterTheMove() {
        assertTrue(SettingsSearch.find("online image generation").none { it.id == "imagegeneration" })
        val entry = SettingsSearch.find("online image generation", includeImageGeneration = true)
            .single { it.id == "imagegeneration" }
        assertEquals("tools", entry.category)
        assertEquals("imagegeneration", entry.section)
        assertTrue(SettingsSearch.find("assistant image generation", includeImageGeneration = true)
            .any { it.id == entry.id })
    }


    @Test fun enhancedThinkingDisplayStaysInDeveloperWithItsOwnSearchAnchor() {
        for (query in listOf("Enhanced thinking display", "live app activity", "tool activity")) {
            val target = SettingsSearch.find(query).single { it.id == "enhancedthinking" }
            assertEquals("Enhanced thinking display", target.title)
            assertEquals("developer", target.category)
            assertEquals("enhancedthinking", target.section)
            assertEquals("developerai", SettingsSearch.destinationCategory(target.category, target.section))
        }
    }

    @Test fun exactLocalModelDisplayHasADistinctDeveloperDestination() {
        for (query in listOf("Show local model", "exact model identity", "quantization revision", "task router answer")) {
            val target = SettingsSearch.find(query).single { it.id == "showlocalmodel" }
            assertEquals("Show local model", target.title)
            assertEquals("developer", target.category)
            assertEquals("showlocalmodel", target.section)
            assertEquals("developerai", SettingsSearch.destinationCategory(target.category, target.section))
        }
        assertNotEquals(SettingsSearch.entries.single { it.id == "enhancedthinking" }.section,
            SettingsSearch.entries.single { it.id == "showlocalmodel" }.section)
    }

    @Test fun automaticTaskRoutingSearchOpensLocalAiSettingsWithoutDeveloperUnlock() {
        for (query in listOf("Automatic task routing", "Fast model prepass", "small pack latency")) {
            val entry = SettingsSearch.find(query).single { it.id == "automatictaskrouting" }
            assertEquals("assistant", entry.category)
            assertEquals("models", entry.section)
            assertEquals("assistant", SettingsSearch.destinationCategory(entry.category, entry.section))
        }
    }

    @Test fun circleRippleAndSpeedAreOverlayEffectSettings() {
        for (query in listOf("CTS ripple animation", "Circle to Search ripple", "edge haze screen entrance")) {
            assertTrue(query, SettingsSearch.find(query).any {
                it.id == "ctsripple" && it.category == "overlayfx" && it.section == "ctsripple"
            })
        }
        val speed = SettingsSearch.find("CTS Ripple speed").first()
        assertEquals("Ripple speed", speed.title)
        assertTrue(SettingsSearch.find("Ripple speed").any { it.id == speed.id })
        assertEquals("ctsripplespeed", speed.id)
        assertEquals("overlayfx", speed.category)
        assertEquals("ctsripplespeed", speed.section)
        assertTrue(SettingsSearch.find("duration milliseconds ms").any { it.id == speed.id })
    }

    @Test fun regroupedLinksPreserveAnchorsAndOnlyDeveloperGroupsStayLocked() {
        mapOf("developerai" to listOf("optionalmodels", "explicitmemory", "enhancedthinking", "showlocalmodel"),
            "developercompatibility" to listOf("editcompatibility", "patterns", "updaterepository")).forEach { (destination, anchors) ->
            assertTrue(SettingsSearch.isDeveloperCategory(destination))
            anchors.forEach { anchor -> assertEquals(destination, SettingsSearch.destinationCategory("developer", anchor)) }
        }
        // Former developer effects links now open the Overlay & chat effects submenu, which needs no unlock.
        for (anchor in listOf("ctsripple", "ctsripplespeed", "chattopfade")) {
            assertEquals("overlayfx", SettingsSearch.destinationCategory("developer", anchor))
            assertEquals("appearance", SettingsSearch.destinationCategory("developereffects", anchor))
        }
        assertEquals("overlayfx", SettingsSearch.destinationCategory("appearance", "ctsripple"))
        assertTrue(SettingsSearch.isDeveloperCategory("funmodes"))
        assertEquals("funmodes", SettingsSearch.find("Fun modes").first().category)
        listOf("assistant", "appearance", "tools", "processing", "search", "storage", "chatbehavior", "overlayfx").forEach {
            assertFalse(SettingsSearch.isDeveloperCategory(it))
        }
        for (id in listOf("ctsripple", "ctsedge", "assistantripple", "assistantedge", "chattopfade")) {
            val entry = SettingsSearch.entries.single { it.id == id }
            assertEquals("overlayfx", entry.category)
            assertEquals("overlayfx", SettingsSearch.destinationCategory(entry.category, entry.section))
        }
    }

    @Test fun removedExperimentalCacheCannotBeFoundWhileLocalComputeRemainsAvailable() {
        for (query in listOf("TurboQuant", "Attention cache", "quantized KV cache")) {
            assertTrue(query,SettingsSearch.find(query).isEmpty())
        }
        val compute=SettingsSearch.find("Vulkan").single { it.id == "localcompute" }
        assertEquals("assistant",compute.category)
        assertEquals("models",compute.section)
        assertFalse(SettingsSearch.isDeveloperCategory(SettingsSearch.destinationCategory(compute.category,compute.section)))
    }

}
