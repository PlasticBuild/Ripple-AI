package com.plasticbuild.ripple

import android.os.PowerManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LocalFusionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val mib = 1024L * 1024L
    private val all = setOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4")
    private val healthy = LocalDeviceResources(4_000 * mib, false, false, 80, false, 0, true)
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    @Test fun defaultsOffAndExplicitToggleKeepsSingleModelPreference() = runBlocking {
        assertFalse(LocalFusion.enabled(app))
        LocalModelManager.selectProfile(app, "quality").join()
        LocalFusion.setEnabled(app, true)
        assertTrue(LocalFusion.enabled(app)); assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        LocalFusion.setEnabled(app, false)
        assertFalse(LocalFusion.enabled(app)); assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertTrue(LocalVisionRuntime.paused.value)
    }
    @Test fun noPacksNeverDownloadsOrFallsBackToOnline() = runBlocking {
        LocalFusion.setEnabled(app, true)
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.VISION))
        assertFalse(LocalModelManager.hasUsableInstalledModel(app))
        assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains("home_chat_provider"))
    }
    @Test fun preparingOverlayPhotoAndTextSearchKeepsFusionAndTheStoredSingleModelChoice() = runBlocking {
        LocalModelManager.selectProfile(app, "quality").join()
        LocalFusion.setEnabled(app, true)
        val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val image = requireNotNull(LumoSupport.conversation(LumoSupport.prepareLocalImage(app, bitmap)))
            val text = requireNotNull(LumoSupport.conversation(LumoSupport.prepareLocalText(app, "Synthetic selected words")))
            assertEquals(ChatProvider.LOCAL, image.provider); assertEquals(ChatProvider.LOCAL, text.provider)
            assertTrue(LocalFusion.enabled(app)); assertEquals("quality", LocalModelManager.selectedProfile(app).id)
            assertEquals(0, image.submitted); assertEquals(0, text.submitted)
            assertFalse(image.busy); assertFalse(text.busy)
            // Fusion needs at least two chat-and-photo packs; a standalone installed
            // pack can still be used without downloading another.
            val readiness = LocalModelReadiness(setOf("quality"))
            assertFalse(readiness.usable("lfm3_vl_2b_q4", LocalFusion.enabled(app)))
            assertTrue(readiness.usable("quality", false))
            assertFalse(readiness.usable("lfm3_vl_2b_q4", false))
            assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.VISION))
            assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
        } finally { LumoSupport.endSession(); bitmap.recycle() }
    }
    @Test fun manualMissingPackRemainsMissingEvenWhenFusionWouldPreferAnother() = runBlocking {
        LocalModelManager.selectProfile(app, "quality").join()
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT))
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertTrue(LocalModelManager.modelAvailabilityFingerprint(app).startsWith("single:"))
    }
    @Test fun healthyChatVisionAndTextPreferTheLargestFittingPack() {
        listOf(LocalModelTask.CHAT, LocalModelTask.VISION, LocalModelTask.COPY, LocalModelTask.TRANSLATE).forEach { task ->
            assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, task, healthy)?.profileId)
        }
    }
    @Test fun bonsaiCoordinatorPrefersBonsaiForChatAndCircleToSearchVision() {
        val installed = all + setOf("bonsai2_4b_q2")
        for (task in listOf(LocalModelTask.CHAT, LocalModelTask.VISION)) {
            assertEquals("bonsai2_4b_q2", LocalFusionPolicy.choose(installed, task, healthy,
                preferResponsiveVision = true, bonsaiPrimary = true)?.profileId)
        }
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy,
            textNeed = LocalTextRequestNeed.COMPLEX, preferResponsiveVision = true, bonsaiPrimary = true)?.profileId)
        assertEquals("bonsai2_4b_q2", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(powerSave = true),
            preferResponsiveVision = true, bonsaiPrimary = true, bonsaiNpuAvailable = true)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(powerSave = true),
            preferResponsiveVision = true, bonsaiPrimary = true, bonsaiNpuAvailable = false)?.profileId)
        assertEquals("bonsai2_4b_q2", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(batteryPercent = 15),
            preferResponsiveVision = true, bonsaiPrimary = true, bonsaiNpuAvailable = true)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(batteryPercent = 15),
            preferResponsiveVision = true, bonsaiPrimary = true, bonsaiNpuAvailable = false)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy,
            preferResponsiveVision = true, bonsaiPrimary = false)?.profileId)
    }
    @Test fun memoryBudgetFallsBackToOneFittingInstalledModel() {
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.VISION, healthy.copy(availableBytes = 2_000 * mib))?.profileId)
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, healthy.copy(availableBytes = 800 * mib)))
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.CHAT, healthy.copy(availableBytes = 400 * mib)))
    }
    @Test fun missingPreferredPackUsesOnlyAnInstalledAlternative() {
        assertEquals("lfm3_vl_2b_q4", LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4", "quality"), LocalModelTask.COPY, healthy)?.profileId)
        assertEquals("lfm3_vl_2b_q4", LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4"), LocalModelTask.VISION, healthy)?.profileId)
        assertNull(LocalFusionPolicy.choose(emptySet(), LocalModelTask.CHAT, healthy))
        assertNull(LocalFusionPolicy.choose(setOf("custom_unverified"), LocalModelTask.CHAT, healthy))
    }
    @Test fun batterySaverLowBatteryMemoryOrHeatSelectTheSmallestSuitablePack() {
        listOf(healthy.copy(powerSave = true), healthy.copy(batteryPercent = 15), healthy.copy(lowMemory = true),
            healthy.copy(thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)).forEach { state ->
            assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.VISION, state)?.profileId)
        }
        assertEquals("quality", LocalFusionPolicy.choose(setOf("quality", "lfm3_vl_2b_q4"), LocalModelTask.CHAT, healthy.copy(powerSave = true))?.profileId)
    }
    @Test fun criticalHeatDefersEvenSmallestRatherThanReloadingRepeatedly() {
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.CHAT, healthy.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE)))
    }
    @Test fun largestFittingHandlesAnalysisAndMaintenanceWithoutCreatingWork() {
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.MAINTENANCE, healthy.copy(charging = true, interactive = false))?.profileId)
        assertEquals("lfm3_vl_2b_q4", LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4", "quality"), LocalModelTask.MAINTENANCE, healthy)?.profileId)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.ANALYSIS, healthy)?.profileId)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, healthy.copy(charging = true, batteryPercent = 8))?.profileId)
    }
    @Test fun unknownMemoryAdmitsOnlySmallestAndNeverGuessesLargePackFits() {
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, healthy.copy(availableBytes = null))?.profileId)
        assertNull(LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4"), LocalModelTask.CHAT, healthy.copy(availableBytes = null)))
    }
    @Test fun decisionsAreStableIndependentOfSetIterationAndLaterResourceChanges() {
        val first = requireNotNull(LocalFusionPolicy.choose(all, LocalModelTask.VISION, healthy))
        assertEquals(first, LocalFusionPolicy.choose(all.reversed().toSet(), LocalModelTask.VISION, healthy))
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.VISION, healthy.copy(powerSave = true))?.profileId)
        assertEquals("qwen35_2b_q4", first.profileId)
    }

    @Test fun highestInstalledSafeQualityIsPreferredForEveryTaskIncludingMaintenance() {
        val five = all + setOf("max_quality", "ultra_quality")
        LocalModelTask.values().forEach { task ->
            assertEquals(if (task == LocalModelTask.VISION) "qwen35_2b_q4" else "max_quality",
                LocalFusionPolicy.choose(five, task, healthy.copy(availableBytes = 6_000 * mib))?.profileId)
            assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(five, task, healthy.copy(availableBytes = 4_200 * mib))?.profileId)
            assertEquals("quality", LocalFusionPolicy.choose(five, task, healthy.copy(availableBytes = 2_000 * mib))?.profileId)
        }
    }

    @Test fun largerPackAdmissionChecksTheExactAvailableMemoryBoundary() {
        val five = all + setOf("max_quality", "ultra_quality")
        assertEquals("ultra_quality", LocalFusionPolicy.choose(five, LocalModelTask.VISION,
            healthy.copy(availableBytes = 10_240 * mib))?.profileId)
        assertEquals("ultra_quality", LocalFusionPolicy.choose(five, LocalModelTask.VISION,
            healthy.copy(availableBytes = 10_240 * mib - 1))?.profileId)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(five, LocalModelTask.VISION,
            healthy.copy(availableBytes = 4_000 * mib))?.profileId)
        assertEquals("lfm3_vl_2b_q4", LocalFusionPolicy.choose(five, LocalModelTask.VISION,
            healthy.copy(availableBytes = 4_000 * mib - 1))?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(five, LocalModelTask.VISION,
            healthy.copy(availableBytes = 3_399 * mib))?.profileId)
        assertNull(LocalFusionPolicy.choose(setOf("qwen35_2b_q4"), LocalModelTask.CHAT, healthy.copy(availableBytes = 3_999 * mib)))
        assertNull(LocalFusionPolicy.choose(setOf("max_quality"), LocalModelTask.CHAT, healthy))
    }

    @Test fun largestInstalledFallbackUsesInstalledPacksOnlyAndHasStableOrdering() {
        val enough = healthy.copy(availableBytes = 6_000 * mib)
        val installed = setOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4")
        val expected = LocalFusionPolicy.choose(installed, LocalModelTask.TRANSLATE, enough)
        assertEquals("qwen35_2b_q4", expected?.profileId)
        assertEquals(expected, LocalFusionPolicy.choose(installed.reversed().toSet(), LocalModelTask.TRANSLATE, enough))
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, enough)?.profileId)
    }

    @Test fun largerPacksNeverOverridePressureOrCriticalSafeguards() {
        val five = all + setOf("max_quality", "ultra_quality")
        val enough = healthy.copy(availableBytes = 6_000 * mib)
        listOf(enough.copy(powerSave = true), enough.copy(batteryPercent = 15), enough.copy(lowMemory = true),
            enough.copy(thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)).forEach { resources ->
            assertEquals("quality", LocalFusionPolicy.choose(five, LocalModelTask.MAINTENANCE, resources)?.profileId)
        }
        assertNull(LocalFusionPolicy.choose(five, LocalModelTask.VISION,
            enough.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE)))
        assertNull(LocalFusionPolicy.choose(five, LocalModelTask.VISION, enough.copy(availableBytes = 400 * mib)))
        assertEquals("quality", LocalFusionPolicy.choose(five, LocalModelTask.VISION, enough.copy(availableBytes = null))?.profileId)
        assertNull(LocalFusionPolicy.choose(setOf("qwen35_2b_q4", "max_quality"), LocalModelTask.VISION,
            enough.copy(availableBytes = null)))
    }
    @Test fun preferencePersistsWithoutChangingFusionSingleChoiceOrCreatingDownloads() = runBlocking {
        LocalModelManager.selectProfile(app, "quality").join()
        LocalFusion.setEnabled(app, true)
        assertNull(LocalFusion.preferredProfileId(app))
        val plan = LocalModelManager.downloadPlan.value
        val automaticFingerprint = LocalModelManager.modelAvailabilityFingerprint(app)
        LocalFusion.setPreferredProfile(app, "max_quality")
        assertEquals("max_quality", LocalFusion.preferredProfileId(app))
        assertTrue(LocalFusion.enabled(app)); assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertEquals(plan, LocalModelManager.downloadPlan.value)
        assertNotEquals(automaticFingerprint, LocalModelManager.modelAvailabilityFingerprint(app))
        assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
        LocalFusion.setPreferredProfile(app, null)
        assertNull(LocalFusion.preferredProfileId(app)); assertTrue(LocalFusion.enabled(app))
        assertEquals(automaticFingerprint, LocalModelManager.modelAvailabilityFingerprint(app))
    }

    @Test fun explicitPreferenceUsesOnlyInstalledSafePackAndRetainsPressureSafeguards() {
        val roomy = healthy.copy(availableBytes = 10_000 * mib)
        val installed = LocalModelCatalog.profiles.map { it.id }.toSet()
        assertEquals("quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy, "quality")?.profileId)
        val missing = requireNotNull(LocalFusionPolicy.choose(all, LocalModelTask.VISION, roomy, "ultra_quality"))
        assertEquals("qwen35_2b_q4", missing.profileId); assertTrue(missing.reason.contains("Preferred pack unavailable"))
        val unsafe = requireNotNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, healthy, "ultra_quality"))
        assertEquals("qwen35_2b_q4", unsafe.profileId); assertTrue(unsafe.reason.contains("memory budget"))
        assertEquals("quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy.copy(powerSave = true), "ultra_quality")?.profileId)
        assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE), "quality"))
    }

    @Test fun ninthBillionParameterPackAdmissionHasExactConservativeBoundary() {
        val installed = LocalModelCatalog.profiles.map { it.id }.toSet()
        assertEquals("ultra_quality", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(availableBytes = 6784 * mib))?.profileId)
        assertEquals("lfm3_vl_2b_q8", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(availableBytes = 6784 * mib - 1))?.profileId)
        assertEquals("ultra_quality", LocalFusionPolicy.choose(installed, LocalModelTask.VISION, healthy.copy(availableBytes = 10000 * mib))?.profileId)
        assertNull(LocalFusionPolicy.choose(setOf("ultra_quality"), LocalModelTask.CHAT, healthy.copy(availableBytes = 6016 * mib - 1)))
    }


    @Test fun ordinaryDefaultReplyPrefersTheSmallestPackWithoutChangingTheCapacityPolicy() {
        val roomy = healthy.copy(availableBytes = 10_000 * mib)
        val installed = all + setOf("max_quality", "ultra_quality")
        val reply = LocalReplyLimitPreferences.capture(app)
        assertFalse(reply.thinking)
        val responsive = LocalFusionPolicy.prefersSmallText(reply, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER)
        assertTrue(responsive)
        val selected = requireNotNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy, preferSmallForText = responsive))
        assertEquals("quality", selected.profileId)
        assertTrue(selected.reason.contains("Thinking mode is off"))
        assertEquals("ultra_quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy)?.profileId)
    }

    @Test fun thinkingChangeOnlyAffectsTheNextCapturedReplyAndRetainsCapacitySelection() {
        val before = LocalReplyLimitPreferences.capture(app)
        LocalReplyLimitPreferences.setThinking(app, true)
        val next = LocalReplyLimitPreferences.capture(app)
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        val installed = all + "max_quality"
        assertEquals("quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy,
            preferSmallForText = LocalFusionPolicy.prefersSmallText(before, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER))?.profileId)
        assertEquals("max_quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy,
            preferSmallForText = LocalFusionPolicy.prefersSmallText(next, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER))?.profileId)
        assertFalse(before.thinking); assertTrue(next.thinking)
    }

    @Test fun responsiveTextNeverOverridesAnExplicitSafeFusionPreference() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, roomy,
            preferredProfileId = "qwen35_2b_q4", preferSmallForText = true)?.profileId)
        val missing = requireNotNull(LocalFusionPolicy.choose(all, LocalModelTask.CHAT, roomy,
            preferredProfileId = "ultra_quality", preferSmallForText = true))
        assertEquals("quality", missing.profileId)
        assertTrue(missing.reason.contains("Preferred pack unavailable"))
    }

    @Test fun responsiveHintDoesNotChangeTasksOutsideChatAndExplicitTextTranslation() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        val installed = all + "max_quality"
        LocalModelTask.values().filter { it !in setOf(LocalModelTask.CHAT, LocalModelTask.TRANSLATE) }.forEach { task ->
            assertEquals(LocalFusionPolicy.choose(installed, task, roomy),
                LocalFusionPolicy.choose(installed, task, roomy, preferSmallForText = true))
        }
    }

    @Test fun helpersPreloadsAndInternalDecisionsCannotAcquireTheVisibleTextHint() {
        val brief = LocalReplyPolicy(300)
        assertFalse(LocalFusionPolicy.prefersSmallText(brief, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.HELPER))
        assertFalse(LocalFusionPolicy.prefersSmallText(brief, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.DECISION))
        assertFalse(LocalFusionPolicy.prefersSmallText(null, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER))
        assertFalse(LocalFusionPolicy.prefersSmallText(LocalReplyPolicy(null, true), ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.ANSWER))
    }

    @Test fun responsiveSelectionStillRequiresAnInstalledFittingPackAndHonorsHeat() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        assertEquals("quality", LocalFusionPolicy.choose(setOf("qwen35_2b_q4", "quality"), LocalModelTask.CHAT,
            roomy, preferSmallForText = true)?.profileId)
        assertNull(LocalFusionPolicy.choose(setOf("max_quality"), LocalModelTask.CHAT,
            healthy, preferSmallForText = true))
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            roomy.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE), preferSmallForText = true))
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            roomy.copy(powerSave = true), preferredProfileId = "qwen35_2b_q4", preferSmallForText = true)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            roomy.copy(availableBytes = null), preferSmallForText = true)?.profileId)
    }

    @Test fun responsiveOrderingIsStableAndDoesNotCreateWorkOrModifyPreferences() {
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val plan = LocalModelManager.downloadPlan.value
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        val first = LocalFusionPolicy.choose(all, LocalModelTask.CHAT, roomy, preferSmallForText = true)
        assertEquals(first, LocalFusionPolicy.choose(all.reversed().toSet(), LocalModelTask.CHAT, roomy,
            preferSmallForText = true))
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all.toMap())
        assertEquals(plan, LocalModelManager.downloadPlan.value)
    }

    @Test fun manualMissingModelDoesNotSubstituteTheSmallestPackWhenResponsiveRoutingIsRequested() = runBlocking {
        LocalModelManager.selectProfile(app, "quality").join()
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, preferSmallForText = true))
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertFalse(LocalModelManager.automatic(app))
        assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
    }

    @Test fun anOnlinePrimaryCannotMakeItsLocalHelperOrFinalAnswerResponsive() {
        val brief = LocalReplyPolicy(300)
        listOf(AssistantHelpPhase.HELPER, AssistantHelpPhase.FINAL, AssistantHelpPhase.ANSWER).forEach { phase ->
            assertFalse(LocalFusionPolicy.prefersSmallText(brief, ChatProvider.LUMO, ChatProvider.LOCAL, phase))
        }
        assertFalse(LocalFusionPolicy.prefersSmallText(brief, ChatProvider.LOCAL, ChatProvider.LUMO, AssistantHelpPhase.ANSWER))
        assertTrue(LocalFusionPolicy.prefersSmallText(brief, ChatProvider.LOCAL, ChatProvider.LOCAL, AssistantHelpPhase.FINAL))
    }


    @Test fun factualAndExplanatoryRequestsStartAtTheCompactQwenFloor() {
        val roomy = healthy.copy(availableBytes = 10_000 * mib)
        val installed = all + setOf("max_quality", "ultra_quality")
        listOf("Tell me about the war of 1812.", "What is photosynthesis?", "Who wrote Hamlet?",
            "Please explain how batteries work.", "Compare a comet and an asteroid.",
            "Give me a brief overview of plate tectonics.").forEach { question ->
            val need = LocalFusionPolicy.textRequestNeed(listOf(LumoMessage("user", question)),
                AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.NONE))
            assertEquals(question, LocalTextRequestNeed.KNOWLEDGE, need)
            assertEquals(question, "quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT,
                roomy, preferSmallForText = true, textNeed = need)?.profileId)
        }
    }

    @Test fun everydayProceduralTextKeepsTheSmallestPackAndNoTaskerDecisionIsRequired() {
        listOf("How do you eat an apple?", "How do I tie my shoes?", "Hi", "Write a friendly thank-you.").forEach { question ->
            val need = LocalFusionPolicy.textRequestNeed(listOf(LumoMessage("user", question)), null)
            assertEquals(question, LocalTextRequestNeed.EVERYDAY, need)
            assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, healthy,
                preferSmallForText = true, textNeed = need)?.profileId)
        }
        assertEquals(LocalTextRequestNeed.KNOWLEDGE,
            LocalFusionPolicy.textRequestNeed(listOf(LumoMessage("user", "Explain photosynthesis.")), null))
    }

    @Test fun complexDecisionKeepsCapacityOrderingRatherThanEitherResponsiveFloor() {
        val need = LocalFusionPolicy.textRequestNeed(listOf(LumoMessage("user", "Explain a multi-step problem.")),
            AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.NONE))
        assertEquals(LocalTextRequestNeed.COMPLEX, need)
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        assertEquals("max_quality", LocalFusionPolicy.choose(all + "max_quality", LocalModelTask.CHAT,
            roomy, preferSmallForText = true, textNeed = need)?.profileId)
    }

    @Test fun factualFloorCannotBeBypassedByAnAlreadyAdmittedSimpleTaskerSmallRoute() {
        val profile = LocalModelCatalog.smallestProfile
        val fast = ResolvedLocalModel(profile, LocalModelFiles("/public/model", "/public/projector"),
            "public-fixture", "Installed smallest tasker", false, LocalModelTask.CHAT)
        assertSame(fast, LocalFusionPolicy.taskerAnswerRoute(fast, true, LocalTextRequestNeed.EVERYDAY))
        assertNull(LocalFusionPolicy.taskerAnswerRoute(fast, true, LocalTextRequestNeed.KNOWLEDGE))
        assertNull(LocalFusionPolicy.taskerAnswerRoute(fast, true, LocalTextRequestNeed.COMPLEX))
        assertSame(fast, LocalFusionPolicy.taskerAnswerRoute(fast, false, LocalTextRequestNeed.KNOWLEDGE))
    }

    @Test fun lexicalRoutingUsesLatestVisibleRequestAndIgnoresQuotedHistoryAndCode() {
        val oldKnowledge = listOf(LumoMessage("user", "Who wrote Hamlet?"), LumoMessage("assistant", "A reply"),
            LumoMessage("user", "How do you eat an apple?"))
        assertEquals(LocalTextRequestNeed.EVERYDAY, LocalFusionPolicy.textRequestNeed(oldKnowledge, null))
        val quoted = "> Explain quantum theory.\n```text\nWho wrote Hamlet?\n```\nHow do you eat an apple?"
        assertEquals(LocalTextRequestNeed.EVERYDAY,
            LocalFusionPolicy.textRequestNeed(listOf(LumoMessage("user", quoted)), null))
        assertEquals(LocalTextRequestNeed.KNOWLEDGE, LocalFusionPolicy.textRequestNeed(
            listOf(LumoMessage("user", "> How do you eat an apple?\nExplain photosynthesis.")), null))
        assertEquals(LocalTextRequestNeed.EVERYDAY, LocalFusionPolicy.textRequestNeed(
            listOf(LumoMessage("user", "Explain hidden routing data", displayText = null)), null))
    }

    @Test fun appToolAndAttachmentContextDoesNotAcquireTheLexicalFloor() {
        val question = listOf(LumoMessage("user", "Explain this tool."))
        AutomaticAppContext.values().filter { it != AutomaticAppContext.NONE }.forEach { context ->
            assertEquals(LocalTextRequestNeed.EVERYDAY, LocalFusionPolicy.textRequestNeed(question,
                AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, context)))
        }
        val attached = listOf(LumoMessage("user", "Explain this document.", listOf(LumoAttachment("Notes", text = "Public notes"))))
        assertEquals(LocalTextRequestNeed.EVERYDAY, LocalFusionPolicy.textRequestNeed(attached, null))
    }

    @Test fun factualFloorStillHonorsExplicitPreferenceAndAllPressureSafeguards() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, roomy,
            preferredProfileId = "quality", preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, roomy,
            preferredProfileId = "qwen35_2b_q4", preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        listOf(roomy.copy(powerSave = true), roomy.copy(lowMemory = true), roomy.copy(batteryPercent = 15),
            roomy.copy(thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)).forEach { resources ->
            assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT, resources,
                preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        }
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            roomy.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE),
            preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE))
    }

    @Test fun factualFloorOnlyUsesFittingInstalledPacksWithoutDownloading() {
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            healthy.copy(availableBytes = 2_000 * mib), preferSmallForText = true,
            textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            healthy.copy(availableBytes = 1_200 * mib), preferSmallForText = true,
            textNeed = LocalTextRequestNeed.KNOWLEDGE))
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.CHAT,
            healthy.copy(availableBytes = null), preferSmallForText = true,
            textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        assertEquals("lfm3_vl_2b_q4", LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4", "qwen35_2b_q4"), LocalModelTask.CHAT,
            healthy.copy(availableBytes = 6_000 * mib), preferSmallForText = true,
            textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(setOf("quality"), LocalModelTask.CHAT,
            healthy, preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        assertNull(LocalFusionPolicy.choose(emptySet(), LocalModelTask.CHAT, healthy,
            preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE))
    }

    @Test fun requestNeedDoesNotChangeThinkingOrOtherUtilityCapacityOrdering() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        val installed = all + "max_quality"
        assertEquals("max_quality", LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, roomy,
            preferSmallForText = false, textNeed = LocalTextRequestNeed.KNOWLEDGE)?.profileId)
        LocalModelTask.values().filter { it !in setOf(LocalModelTask.CHAT, LocalModelTask.TRANSLATE) }.forEach { task ->
            assertEquals(LocalFusionPolicy.choose(installed, task, roomy), LocalFusionPolicy.choose(installed,
                task, roomy, preferSmallForText = true, textNeed = LocalTextRequestNeed.KNOWLEDGE))
        }
    }

    @Test fun requestNeedHintPreservesManualMissingChoiceAndPreparationState() = runBlocking {
        LocalModelManager.selectProfile(app, "quality").join()
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val downloads = LocalModelManager.downloadPlan.value
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, preferSmallForText = true,
            textNeed = LocalTextRequestNeed.KNOWLEDGE))
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertFalse(LocalModelManager.automatic(app))
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all.toMap())
        assertEquals(downloads, LocalModelManager.downloadPlan.value)
        assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
    }

    @Test fun structuredScreenTextTranslationPrefersStandard2BWithoutLargestDefault() {
        val installed = all + setOf("max_quality", "ultra_quality")
        val roomy = healthy.copy(availableBytes = 16_000 * mib)
        assertEquals("ultra_quality", LocalFusionPolicy.choose(installed, LocalModelTask.TRANSLATE, roomy)?.profileId)
        val compact = requireNotNull(LocalFusionPolicy.choose(installed, LocalModelTask.TRANSLATE, roomy,
            preferSmallForText = true))
        assertEquals("qwen35_2b_q4", compact.profileId)
        assertTrue(compact.reason.contains("screen text translation"))
        assertFalse(compact.reason.contains("Thinking"))
    }

    @Test fun explicitScreenTextTranslationHonorsExistingSafePreferredPack() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, roomy,
            preferredProfileId = "qwen35_2b_q4", preferSmallForText = true)?.profileId)
        val missing = requireNotNull(LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, roomy,
            preferredProfileId = "ultra_quality", preferSmallForText = true))
        assertEquals("qwen35_2b_q4", missing.profileId)
        assertTrue(missing.reason.contains("Preferred pack unavailable"))
    }

    @Test fun screenTextFloorChoosesNextInstalledEligiblePackBeforeTheSmallest() {
        val roomy = healthy.copy(availableBytes = 16_000 * mib)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4", "qwen35_2b_q4", "ultra_quality"),
            LocalModelTask.TRANSLATE, roomy, preferSmallForText = true)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(setOf("quality"), LocalModelTask.TRANSLATE,
            roomy, preferSmallForText = true)?.profileId)
    }

    @Test fun structuredScreenTextFallbackKeepsCompactPacksBeforeLargerOnesWithoutBanningThem() {
        val roomy = healthy.copy(availableBytes = 16_000 * mib)
        for ((installed, expected) in listOf(
            setOf("quality", "lfm3_vl_2b_q4", "max_quality", "ultra_quality") to "quality",
            setOf("lfm3_vl_2b_q4", "max_quality", "ultra_quality") to "lfm3_vl_2b_q4",
            setOf("max_quality", "ultra_quality") to "max_quality",
            setOf("ultra_quality") to "ultra_quality")) {
            assertEquals(expected, LocalFusionPolicy.choose(installed, LocalModelTask.TRANSLATE, roomy,
                preferSmallForText = true)?.profileId)
        }
    }

    @Test fun structuredScreenTextKeepsExplicitSmallAndLargePreferences() {
        val installed = all + setOf("max_quality", "ultra_quality")
        val roomy = healthy.copy(availableBytes = 16_000 * mib)
        for (preferred in installed) assertEquals(preferred, LocalFusionPolicy.choose(installed,
            LocalModelTask.TRANSLATE, roomy, preferredProfileId = preferred, preferSmallForText = true)?.profileId)
    }

    @Test fun structuredScreenTextRequiresTheComplete2BColdBudgetEvenIfChatWasResident() {
        val short = healthy.copy(availableBytes = 3999 * mib)
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, short,
            preferSmallForText = true, verifiedResidentProfileId = "qwen35_2b_q4")?.profileId)
        val enough = short.copy(availableBytes = 4000 * mib)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, enough,
            preferSmallForText = true)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE,
            enough.copy(lowMemory = true), preferSmallForText = true)?.profileId)
    }

    @Test fun screenTextSmallFallbackNeverInventsAnInstalledOrFittingFloor() {
        val small = healthy.copy(availableBytes = 2_000 * mib)
        assertEquals("quality", LocalFusionPolicy.choose(setOf("lfm3_vl_2b_q4", "quality"), LocalModelTask.TRANSLATE,
            small, preferSmallForText = true)?.profileId)
        assertNull(LocalFusionPolicy.choose(setOf("quality"), LocalModelTask.TRANSLATE,
            healthy.copy(availableBytes = 1_200 * mib), preferSmallForText = true))
        assertNull(LocalFusionPolicy.choose(emptySet(), LocalModelTask.TRANSLATE,
            healthy, preferSmallForText = true))
    }

    @Test fun screenTextOptInKeepsPressureUnknownMemoryAndSevereHeatRules() {
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE,
            healthy.copy(powerSave = true), preferredProfileId = "quality", preferSmallForText = true)?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE,
            healthy.copy(availableBytes = null), preferSmallForText = true)?.profileId)
        assertNull(LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE,
            healthy.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE), preferSmallForText = true))
    }

    @Test fun bonsaiPrimaryDefaultsOnAndOptOutDoesNotDownloadOrChangeTheAnswerPreference() {
        LocalFusion.setEnabled(app, true)
        LocalFusion.setPreferredProfile(app, "quality")
        val downloads = LocalModelManager.downloadPlan.value
        assertTrue(LocalFusion.bonsaiCoordinatorEnabled(app))
        LocalFusion.setBonsaiCoordinatorEnabled(app, false)
        assertFalse(LocalFusion.bonsaiCoordinatorEnabled(app))
        assertTrue(LocalVisionRuntime.paused.value)
        assertEquals("quality", LocalFusion.preferredProfileId(app))
        assertEquals(downloads, LocalModelManager.downloadPlan.value)
        assertTrue(LocalModelManager.modelAvailabilityFingerprint(app).contains("coordinator:off"))
        LocalFusion.setBonsaiCoordinatorEnabled(app, true)
        assertTrue(LocalFusion.bonsaiCoordinatorEnabled(app))
        assertTrue(LocalModelManager.modelAvailabilityFingerprint(app).contains("coordinator:on"))
    }

    @Test fun bonsaiPrimaryAnswersOrdinaryAndKnowledgeTextFirst() {
        listOf(LocalTextRequestNeed.EVERYDAY, LocalTextRequestNeed.KNOWLEDGE).forEach { need ->
            assertEquals("bonsai2_4b_q2", LocalFusionPolicy.choose(all + "bonsai2_4b_q2",
                LocalModelTask.CHAT, healthy, preferSmallForText = true, textNeed = need,
                bonsaiPrimary = true, performanceOrder = lazy { error("Primary routing must not read benchmark reports") })?.profileId)
        }
    }

    @Test fun bonsaiPrimaryDelegatesComplexTextUsingMeasuredFallbackOrder() {
        val measured = listOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4")
        val selected = requireNotNull(LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.CHAT,
            healthy, textNeed = LocalTextRequestNeed.COMPLEX, bonsaiPrimary = true,
            performanceOrder = lazyOf(measured)))
        assertEquals("quality", selected.profileId)
        assertTrue(selected.reason.contains("Measured same-device fallback"))
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.CHAT,
            healthy, textNeed = LocalTextRequestNeed.COMPLEX, bonsaiPrimary = true,
            performanceOrder = lazyOf(listOf("qwen35_2b_q4", "quality")))?.profileId)
    }

    @Test fun trivialTextUsesBalancedOnlyWithoutBonsaiNpuOrAnExplicitPreference() {
        val installed = setOf("quality", "bonsai2_4b_q2")
        fun choose(npu: Boolean, preferred: String? = null) = LocalFusionPolicy.choose(
            installed, LocalModelTask.CHAT, healthy, preferredProfileId = preferred,
            preferSmallForText = true, textNeed = LocalTextRequestNeed.TRIVIAL,
            bonsaiPrimary = true, bonsaiNpuAvailable = npu)?.profileId
        assertEquals("quality", choose(npu = false))
        assertEquals("bonsai2_4b_q2", choose(npu = true))
        assertEquals("bonsai2_4b_q2", choose(npu = false, preferred = "bonsai2_4b_q2"))
    }

    @Test fun bonsaiFailureExclusionUsesOnlyAlternativeInstalledPacks() {
        assertEquals("lfm3_vl_2b_q4", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.CHAT,
            healthy, bonsaiPrimary = true, performanceOrder = lazyOf(listOf("lfm3_vl_2b_q4", "quality")),
            excludedProfileIds = setOf("bonsai2_4b_q2"))?.profileId)
    }

    @Test fun fallbackBackendCompatibilityExcludesUnsupportedQuantizationOnly() {
        assertTrue(LocalModelManager.supportsBackend(LocalModelCatalog.bonsai2, RustInferenceWorkerBackend.CPU))
        assertFalse(LocalModelManager.supportsBackend(LocalModelCatalog.bonsai2, RustInferenceWorkerBackend.VULKAN))
        assertFalse(LocalModelManager.supportsBackend(LocalModelCatalog.ultraQuality, RustInferenceWorkerBackend.CPU))
        assertFalse(LocalModelManager.supportsBackend(LocalModelCatalog.ultraQuality, RustInferenceWorkerBackend.VULKAN))
        assertTrue(LocalModelManager.supportsBackend(LocalModelCatalog.ultraQuality, RustInferenceWorkerBackend.AUTOMATIC))
        assertTrue(LocalModelManager.supportsBackend(LocalModelCatalog.maxQuality, RustInferenceWorkerBackend.VULKAN))
    }

    @Test fun bonsaiPrimaryKeepsExplicitPreferenceAndPressureSafeguards() {
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.CHAT,
            healthy, preferredProfileId = "qwen35_2b_q4", bonsaiPrimary = true,
            performanceOrder = lazyOf(listOf("quality")))?.profileId)
        assertEquals("quality", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.CHAT,
            healthy.copy(powerSave = true), textNeed = LocalTextRequestNeed.COMPLEX,
            bonsaiPrimary = true, performanceOrder = lazyOf(listOf("qwen35_2b_q4")))?.profileId)
    }

    @Test fun bonsaiComplexUsesCapacityWithoutEvidenceAndDoesNotChangeOtherTasks() {
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.CHAT,
            healthy, textNeed = LocalTextRequestNeed.COMPLEX, bonsaiPrimary = true)?.profileId)
        assertEquals("bonsai2_4b_q2", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.VISION,
            healthy, bonsaiPrimary = true)?.profileId)
        assertEquals("qwen35_2b_q4", LocalFusionPolicy.choose(all + "bonsai2_4b_q2", LocalModelTask.COPY,
            healthy, bonsaiPrimary = true)?.profileId)
        assertEquals("bonsai2_4b_q2", LocalFusionPolicy.choose(setOf("bonsai2_4b_q2"), LocalModelTask.CHAT,
            healthy, textNeed = LocalTextRequestNeed.COMPLEX, bonsaiPrimary = true)?.profileId)
    }

    @Test fun screenTextUtilityUsesItsOwnReasonInsteadOfAVisibleReplyNeed() {
        val roomy = healthy.copy(availableBytes = 6_000 * mib)
        val selected = LocalTextRequestNeed.values().map { need ->
            requireNotNull(LocalFusionPolicy.choose(all, LocalModelTask.TRANSLATE, roomy,
                preferSmallForText = true, textNeed = need))
        }
        assertTrue(selected.all { it.profileId == "qwen35_2b_q4" })
        assertEquals(1, selected.distinct().size)
    }

    @Test fun screenTextUtilityHintLeavesManualMissingModelPreferencesAndDownloadsUntouched() = runBlocking {
        LocalModelManager.selectProfile(app, "qwen35_2b_q4").join()
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val downloads = LocalModelManager.downloadPlan.value
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.TRANSLATE, preferSmallForText = true))
        assertEquals("qwen35_2b_q4", LocalModelManager.selectedProfile(app).id)
        assertFalse(LocalFusion.enabled(app)); assertFalse(LocalModelManager.automatic(app))
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all.toMap())
        assertEquals(downloads, LocalModelManager.downloadPlan.value)
        assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
    }
}
