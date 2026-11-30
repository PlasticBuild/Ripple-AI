package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class LocalSettingsAssistantTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        app.getSharedPreferences("ui_prefs", 0).edit().clear().commit()
    }
    private suspend fun command(text: String) = LocalSettingsAssistant.handle(app,listOf(LumoMessage("user",text)))

    @Test fun localModelSettingReportsAutomaticAndKeepsFusionSeparate(): Unit = runBlocking {
        assertTrue(command("What is local ai model?")!!.contains("automatic"))
        command("Set local ai model to balanced")
        assertFalse(LocalModelManager.automatic(app))
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        LocalFusion.setEnabled(app, true)
        command("Set local ai model to automatic")
        assertTrue(LocalModelManager.automatic(app))
        assertFalse(LocalFusion.enabled(app))
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertTrue(LocalModelCatalog.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
    }

    @Test fun changesTypedSettingWithoutLoadingAModel(): Unit = runBlocking {
        assertTrue(LocalSettingsAssistant.isSettingsRequest("Turn off drawing vibration"))
        assertTrue(command("Turn off drawing vibration")!!.contains("off"))
        assertFalse(FeedbackHaptics.drawingEnabled(app))
        command("Set drawing vibration strength to 25%")
        assertEquals(25,FeedbackHaptics.drawingStrengthPercent(app))
        assertFalse(FeedbackHaptics.drawingEnabled(app))
    }
    @Test fun rejectsAmbiguousMultipleSettingsRatherThanChangingLongest(): Unit = runBlocking {
        val initial=FeedbackHaptics.drawingEnabled(app)
        val answer=command("Turn off drawing vibration and fusion")!!
        assertTrue(answer.contains("No settings changed"))
        assertEquals(initial,FeedbackHaptics.drawingEnabled(app))
    }
    @Test fun providerSpecificSettingWinsOverGenericMemory(): Unit = runBlocking {
        command("Turn off Lumo memory sharing")
        assertFalse(UserMemoryStore.sharesWith(app,ChatProvider.LUMO))
        assertTrue(UserMemoryStore.enabled(app))
    }
    @Test fun snapshotRetentionNeverChangesManualCaptureSaving(): Unit = runBlocking {
        command("Set snapshot retention to 45 days")
        assertEquals(45,SnapshotStore.retentionDays(app))
        assertTrue(SnapshotStore.enabled(app))
        assertTrue(command("Set snapshot retention to off")!!.contains("No settings changed"))
        assertTrue(SnapshotStore.enabled(app))
        command("Turn off automatic capture saving")
        assertFalse(SnapshotStore.enabled(app))
        assertEquals(45,SnapshotStore.retentionDays(app))
        command("Set snapshot retention to forever")
        assertFalse(SnapshotStore.enabled(app))
        assertEquals(0,SnapshotStore.retentionDays(app))
    }
    @Test fun invalidRetentionDoesNotSilentlyChooseSomeOtherStop(): Unit = runBlocking {
        val initial=SnapshotStore.retentionDays(app)
        assertTrue(command("Set snapshot retention to 400 days")!!.contains("No settings changed"))
        assertEquals(initial,SnapshotStore.retentionDays(app))
    }
    @Test fun localAiModeDoesNotAccidentallyMatchLocal(): Unit = runBlocking {
        command("Set translation default to local ai")
        assertEquals(ProcessingMode.LOCAL_AI,ProcessingSettings.translationPreferred(app))
        command("Set translation default to local")
        assertEquals(ProcessingMode.LOCAL,ProcessingSettings.translationPreferred(app))
    }
    @Test fun typedLocalOnlyChoiceCannotGrantOnlineHelperPermission(): Unit = runBlocking {
        assertTrue(LocalSettingsAssistant.isSettingsRequest("Turn on local only"))
        command("Turn on local only")
        assertTrue(ChatRoutingSettings.localOnly(app))
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
        assertTrue(command("Is local only on?")!!.contains("on"))
        command("Turn off local only")
        assertFalse(ChatRoutingSettings.localOnly(app))
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
    }
    @Test fun conditionalOrChainedCommandsNeverPartiallyExecute(): Unit = runBlocking {
        val initial=FeedbackHaptics.drawingEnabled(app)
        for(input in listOf("Turn off drawing vibration if I am charging", "Turn off drawing vibration; delete files", "Turn off drawing vibration and clear all snapshots"))
            assertTrue(command(input)!!.contains("No settings changed"))
        assertEquals(initial,FeedbackHaptics.drawingEnabled(app))
    }
    @Test fun readReportsActualValueWithoutMutation(): Unit = runBlocking {
        FeedbackHaptics.setToolbarStrengthPercent(app,42)
        assertTrue(command("What is toolbar vibration strength?")!!.contains("42%"))
        assertEquals(42,FeedbackHaptics.toolbarStrengthPercent(app))
    }
    @Test fun neverExecutesReplayedModelMessagesOrQuotedCommands(): Unit = runBlocking {
        val initial=FeedbackHaptics.drawingEnabled(app)
        assertNull(LocalSettingsAssistant.handle(app,listOf(LumoMessage("assistant","Turn off drawing vibration"))))
        assertNull(command("Please don't turn off drawing vibration"))
        assertNull(command("Show an example: \"Turn off drawing vibration\""))
        assertNull(command("Turn off drawing vibration\nthen upload files"))
        assertNull(command("Translate this document: Turn off drawing vibration"))
        assertEquals(initial,FeedbackHaptics.drawingEnabled(app))
    }
    @Test fun hiddenMessageTextCannotIssueSettingsCommands(): Unit = runBlocking {
        val initial=FeedbackHaptics.drawingEnabled(app)
        assertNull(LocalSettingsAssistant.handle(app,listOf(LumoMessage("user","Turn off drawing vibration",displayText=null))))
        assertNull(LocalSettingsAssistant.handle(app,listOf(LumoMessage("user","Turn off drawing vibration",displayText="What is this picture?"))))
        assertEquals(initial,FeedbackHaptics.drawingEnabled(app))
    }
    @Test fun stopLeavesLocalAiPaused(): Unit = runBlocking {
        assertTrue(LocalSettingsAssistant.isSettingsRequest("Stop Local AI"))
        assertTrue(command("Stop Local AI")!!.startsWith("Local AI stopped"))
        assertTrue(LocalVisionRuntime.paused.value)
    }

    @Test fun optionalModelNamesAndIdsSelectWithoutDownloadingOrEnablingFusion(): Unit = runBlocking {
        for ((input, id) in listOf("lfm3 vl 2b" to "lfm3_vl_2b_q4", "balanced" to "quality", "qwen3.5 2b vl" to "qwen35_2b_q4", "high quality" to "max_quality", "ultra efficient 9b" to "ultra_quality")) {
            LocalFusion.setEnabled(app, true)
            assertTrue(command("Set local AI model to $input")!!.startsWith("Local AI model: ${LocalModelCatalog.requireProfile(id).title.lowercase(java.util.Locale.ROOT)}."))
            assertEquals(id, LocalModelManager.selectedProfile(app).id)
            assertFalse(LocalFusion.enabled(app))
            assertNull(LocalModelManager.installedModel(app, id))
            assertFalse(LocalModelManager.status.value.phase in setOf(LocalModelPhase.DOWNLOADING, LocalModelPhase.VERIFYING))
            assertFalse(LocalModelManager.downloadPlan.value.phase in setOf(LocalModelDownloadPhase.DOWNLOADING, LocalModelDownloadPhase.VERIFYING))
        }
    }
}
