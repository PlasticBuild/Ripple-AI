package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class FirstRunSetupTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var context: Context
    @Before fun reset() {
        LocalModelManager.cancel()
        val privateFiles = temporary.newFolder("private")
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = privateFiles
        }
        listOf("first_run_setup", "circle_custom", "app_prefs", "overlay_prefs", "ui_prefs", "privacy_prefs",
            "OcrSettings", "snapshot_location", "friendly_msg_prefs").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
    }
    @After fun settleBackgroundReads() = runBlocking { LocalModelManager.refresh(context).join(); LocalModelManager.cancel() }
    private fun prepare(first: Long = 1_000L, update: Long = first) = FirstRunSetupPreferences.prepare(context, first, update)
    private fun custom() = context.getSharedPreferences("circle_custom", 0)
    private fun apply(choices: FirstRunChoices, review: Boolean = false, confirmed: Boolean = false) = runBlocking {
        FirstRunSetupPreferences.apply(context, choices, review, confirmed)
    }

    @Test fun freshAppearanceDefaultsDoNotRewriteExplicitExistingChoices() = runBlocking {
        val fresh = FirstRunSetupPreferences.load(context)
        assertFalse(fresh.defaultBrowser)
        assertFalse(fresh.navigationLabels)
        assertTrue(HomeMotionSettings.curvedPagerEnabled(context))
        assertFalse(custom().contains("default_browser_links"))
        assertFalse(custom().contains("show_home_navigation_labels"))
        assertFalse(custom().contains(HomeMotionSettings.CURVED_PAGER_KEY))
        custom().edit().putBoolean("default_browser_links", true).putBoolean("show_home_navigation_labels", true)
            .putBoolean(HomeMotionSettings.CURVED_PAGER_KEY, false).commit()
        val saved = FirstRunSetupPreferences.load(context)
        assertTrue(saved.defaultBrowser)
        assertTrue(saved.navigationLabels)
        assertFalse(HomeMotionSettings.curvedPagerEnabled(context))
        assertTrue(BrowserLinks.useDefault(context))
    }

    @Test fun freshInstallRemainsPendingAcrossRecreationUntilSkipped() {
        assertTrue(prepare())
        context.getSharedPreferences("ui_prefs", 0).edit().putBoolean("theme_initialized", true).commit()
        assertTrue(prepare())
        assertTrue(FirstRunSetupPreferences.pending(context))
        FirstRunSetupPreferences.skip(context)
        assertFalse(prepare())
        assertFalse(FirstRunSetupPreferences.pending(context))
    }

    @Test fun existingUpgradeIsNeverOfferedSetupEvenWithoutStoredPreferences() {
        assertFalse(prepare(update = 2_000L))
        assertFalse(prepare())
        assertFalse(FirstRunSetupPreferences.pending(context))
        assertFalse(apply(FirstRunChoices(chatProvider = "local")))
        assertTrue(custom().all.isEmpty())
        assertFalse(FirstRunSetupPreferences.completed(context))
    }

    @Test fun reviewCompletionHandlesSettingsCardEvenWhenUpgradeWasNotEligible() = runBlocking {
        assertFalse(prepare(update = 2_000L))
        assertFalse(FirstRunSetupPreferences.completed(context))
        assertTrue(FirstRunSetupPreferences.apply(context, FirstRunSetupPreferences.load(context), review = true))
        assertTrue(FirstRunSetupPreferences.completed(context))
        assertFalse(FirstRunSetupPreferences.pending(context))
    }

    @Test fun explicitSkipHandlesSettingsCardWithoutApplyingAnUnfinishedReview() {
        assertFalse(prepare(update = 2_000L))
        val before = custom().all.toMap()
        FirstRunSetupPreferences.skip(context)
        assertTrue(FirstRunSetupPreferences.completed(context))
        assertEquals(before, custom().all)
    }

    @Test fun unavailableInstallationMetadataFailsClosed() {
        assertFalse(prepare(first = 0L, update = 0L))
        assertFalse(FirstRunSetupPreferences.pending(context))
    }

    @Test fun restoredSettingsSuppressSetupWithoutChangingUserChoices() {
        custom().edit().putString("home_chat_provider", "local").putString("translation_processing_preference", "LOCAL_AI").commit()
        val before = custom().all.toMap()
        assertFalse(prepare())
        assertEquals(before, custom().all)
    }

    @Test fun existingPrivateHistoryAlsoSuppressesSetup() {
        File(context.noBackupFilesDir, "lumo-chats").mkdirs()
        assertFalse(prepare())
        assertTrue(File(context.noBackupFilesDir, "lumo-chats").isDirectory)
    }

    @Test fun pendingDialogDoesNotReappearAfterAnApkUpgrade() {
        assertTrue(prepare())
        assertFalse(prepare(update = 2_000L))
        assertFalse(FirstRunSetupPreferences.pending(context))
    }

    @Test fun skipDoesNotSelectDownloadLoadOrUploadAnything() {
        assertTrue(prepare())
        val before = custom().all.toMap()
        FirstRunSetupPreferences.skip(context)
        assertEquals(before, custom().all)
        assertEquals("lumo", LocalAiPreferences.selectedProvider(context))
        assertEquals(ProcessingMode.LOCAL, ProcessingSettings.preferred(context))
        assertEquals(ProcessingMode.LOCAL, ProcessingSettings.translationPreferred(context))
        assertFalse(LumoBackgroundSettings.options(context).enabled)
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun localChatChoiceDoesNotEnableOnlineScreenAssistanceOrDownloadWeights() {
        assertTrue(prepare())
        assertTrue(apply(FirstRunChoices(chatProvider = "local")))
        assertEquals("local", LocalAiPreferences.selectedProvider(context))
        assertEquals("quality", LocalModelManager.selectedProfile(context).id) // Automatic keeps the smallest pack; the default manual choice is not materialized.
        assertEquals(ProcessingMode.LOCAL, ProcessingSettings.preferred(context))
        assertEquals(ProcessingMode.LOCAL, ProcessingSettings.translationPreferred(context))
        assertFalse(LumoBackgroundSettings.options(context).enabled)
        assertNull(LocalModelManager.installedModel(context))
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().isEmpty())
        assertFalse(FirstRunSetupPreferences.pending(context))
    }

    @Test fun explicitOnlineScreenChoicePersistsSeparatelyFromLocalChat() {
        assertTrue(prepare())
        assertTrue(apply(
            FirstRunChoices(chatProvider = "local", modelProfile = "quality", automaticModel = false, screenMode = ProcessingMode.ONLINE)))
        assertEquals("local", LocalAiPreferences.selectedProvider(context))
        assertEquals("quality", LocalModelManager.selectedProfile(context).id)
        assertEquals(ProcessingMode.ONLINE, ProcessingSettings.preferred(context))
        assertEquals(ProcessingMode.ONLINE, ProcessingSettings.translationPreferred(context))
        assertFalse(LumoBackgroundSettings.options(context).enabled)
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun malformedOrStaleChoicesCannotModifyPreferences() {
        assertTrue(prepare())
        assertThrows(IllegalArgumentException::class.java) { apply(FirstRunChoices(modelProfile = "../bad")) }
        assertThrows(IllegalArgumentException::class.java) { apply(FirstRunChoices(chatProvider = "other")) }
        assertThrows(IllegalArgumentException::class.java) { apply(FirstRunChoices(snapshotRetention = 16)) }
        assertThrows(IllegalArgumentException::class.java) { apply(FirstRunChoices(toolbarStrength = 101)) }
        assertTrue(custom().all.isEmpty())
        assertTrue(FirstRunSetupPreferences.pending(context))
        assertFalse(FirstRunSetupPreferences.completed(context))
        FirstRunSetupPreferences.skip(context)
        assertFalse(apply(FirstRunChoices(chatProvider = "local")))
        assertTrue(custom().all.isEmpty())
    }

    @Test fun openingFreshChoicesReadsDefaultsWithoutMaterializingOrSchedulingAnything() = runBlocking {
        val before = custom().all.toMap()
        val loaded = FirstRunSetupPreferences.load(context)
        assertEquals(FirstRunChoices(), loaded)
        assertEquals(100, loaded.activationStrength)
        assertEquals(100, loaded.toolbarStrength)
        assertEquals(100, loaded.drawingStrength)
        assertEquals(before, custom().all)
        assertFalse(context.getSharedPreferences("first_run_setup", 0).contains("eligible"))
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun reviewReadsExistingValuesWithoutPruningOrOverwritingCustomConnections() = runBlocking {
        custom().edit().putString("home_chat_provider", "custom_chat")
            .putString("local_ai_model_profile", "quality")
            .putString(ProcessingSettings.LOCAL_AI_PROVIDER_KEY, "custom_local")
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_online")
            .putBoolean("provider_copy_custom_local", false)
            .putBoolean("provider_translate_custom_online", false)
            .putBoolean("snapshot_history_enabled", false)
            .putInt("lumo_history_days", 0)
            .putBoolean("user_memory_retention_enabled_local", false)
            .putBoolean("show_home_navigation_labels", false).commit()
        custom().edit().putInt("vibration_activation_strength_percent", 35)
            .putInt("vibration_toolbar_strength_percent", 0)
            .putInt("vibration_drawing_strength_percent", 81).commit()
        val memory = File(context.noBackupFilesDir, "user-memory.json")
        memory.writeText(JSONObject().put("version", 2).put("unified", false)
            .put("notes", JSONArray().put(JSONObject().put("text", "An old personal preference")
                .put("source", "local").put("bank", "local").put("at", 1L)))
            .put("seen", JSONArray()).toString())
        val bytes = memory.readBytes()
        val prefs = custom().all.toMap()
        val choices = FirstRunSetupPreferences.load(context)
        assertEquals("custom_chat", choices.chatProvider)
        assertEquals("quality", choices.modelProfile)
        assertFalse(choices.localCopy)
        assertFalse(choices.onlineTranslate)
        assertFalse(choices.unifiedMemory)
        assertFalse(choices.snapshotSaving)
        assertEquals(30, choices.snapshotRetention)
        assertEquals(RetentionChoices.OFF, choices.memoryLocalRetention)
        assertEquals(RetentionChoices.FOREVER, choices.historyRetention)
        assertFalse(choices.navigationLabels)
        assertEquals(35, choices.activationStrength)
        assertEquals(0, choices.toolbarStrength)
        assertEquals(81, choices.drawingStrength)
        assertArrayEquals(bytes, memory.readBytes())
        assertEquals(prefs, custom().all)
        assertTrue(FirstRunSetupPreferences.apply(context, choices, review = true))
        assertArrayEquals(bytes, memory.readBytes())
        assertEquals(prefs, custom().all)
    }

    @Test fun manualCapturePolicyAndRetentionRemainIndependentDuringSetupReview() = runBlocking {
        custom().edit().putBoolean("snapshot_history_enabled", false).putInt("snapshot_retention_days", 45).commit()
        val before = FirstRunSetupPreferences.load(context)
        assertFalse(before.snapshotSaving)
        assertEquals(45, before.snapshotRetention)
        assertTrue(FirstRunSetupPreferences.apply(context, before.copy(snapshotRetention = 0), review = true))
        assertFalse(SnapshotStore.enabled(context))
        assertEquals(0, SnapshotStore.retentionDays(context))
        val forever = FirstRunSetupPreferences.load(context)
        assertFalse(FirstRunSetupPreferences.needsConfirmation(forever, forever.copy(snapshotSaving = true)))
        assertTrue(FirstRunSetupPreferences.apply(context, forever.copy(snapshotSaving = true), review = true))
        assertTrue(SnapshotStore.enabled(context))
        assertEquals(0, SnapshotStore.retentionDays(context))
    }

    @Test fun expandedChoicesRoundTripAndPreserveIndependentProviderPolicies() = runBlocking {
        assertTrue(prepare())
        custom().edit().putString(ProcessingSettings.LOCAL_AI_PROVIDER_KEY, "custom_local")
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_online")
            .putBoolean("provider_copy_custom_local", true).putBoolean("provider_translate_custom_local", true)
            .putBoolean("provider_copy_custom_online", true).putBoolean("provider_translate_custom_online", true)
            .putInt("provider_history_days_custom_online", 90)
            .putString("lumo_background_mode", LumoBackgroundMode.EXPLAIN_SCREEN.name).commit()
        val choices = FirstRunSetupPreferences.load(context).copy(
            chatProvider = "local", modelProfile = "lfm3_vl_2b_q4", fusion = true, localOnly = true,
            privacy = true, localHelper = true, onlineHelper = true,
            screenMode = ProcessingMode.LOCAL_AI, translationMode = ProcessingMode.LOCAL,
            localCopy = false, localTranslate = false, onlineCopy = false, onlineTranslate = false,
            defaultBrowser = false, preload = true, backgroundLumo = true,
            snapshotSaving = false, snapshotAnalysis = false,
            historyRetention = RetentionChoices.OFF, memoryEnabled = false,
            learnLocal = false, shareLocal = false, learnOnline = false, shareOnline = false,
            memoryLocalRetention = RetentionChoices.OFF, memoryOnlineRetention = RetentionChoices.OFF,
            historyOptimizer = false, navigationLabels = false,
            activationHaptic = false, activationStrength = 0,
            toolbarHaptic = true, toolbarStrength = 62, drawingHaptic = false, drawingStrength = 18,
        )
        assertTrue(FirstRunSetupPreferences.apply(context, choices, confirmed = true))
        assertEquals(choices, FirstRunSetupPreferences.load(context))
        assertEquals("custom_local", ProcessingSettings.localAiProvider(context).key)
        assertEquals("custom_online", ProcessingSettings.onlineProvider(context).key)
        assertTrue(ProviderPolicy.copyTextEnabled(context, "local"))
        assertTrue(ProviderPolicy.translateEnabled(context, "lumo"))
        assertEquals(90, ProviderPolicy.historyRetentionDays(context, "custom_online"))
        assertEquals(LumoBackgroundMode.EXPLAIN_SCREEN, LumoBackgroundSettings.options(context).mode)
        assertEquals(30, SnapshotStore.retentionDays(context))
        assertEquals(30, ChatHistoryStore.retentionDays(context))
        LocalModelManager.profiles.forEach { assertNull(LocalModelManager.installedModel(context, it.id)) }
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun retentionAndMemoryStructureChangesRequireExplicitConfirmationBeforeAnyWrites() = runBlocking {
        assertTrue(prepare())
        val original = FirstRunSetupPreferences.load(context)
        val before = custom().all.toMap()
        listOf(original.copy(historyRetention = 7), original.copy(snapshotRetention = 7),
            original.copy(unifiedMemory = false)).forEach { choice ->
            assertTrue(FirstRunSetupPreferences.needsConfirmation(original, choice))
            assertThrows(IllegalArgumentException::class.java) { apply(choice.copy(chatProvider = "local")) }
            assertEquals(before, custom().all)
            assertTrue(context.noBackupFilesDir.listFiles().orEmpty().isEmpty())
            assertTrue(FirstRunSetupPreferences.pending(context))
        }
        assertTrue(FirstRunSetupPreferences.needsConfirmation(original.copy(historyRetention = -1), original.copy(historyRetention = 90)))
        assertTrue(FirstRunSetupPreferences.needsConfirmation(original.copy(memoryOnlineRetention = 0), original.copy(memoryOnlineRetention = 90)))
        assertFalse(FirstRunSetupPreferences.needsConfirmation(original, original.copy(snapshotRetention = 0, historyRetention = 90)))
    }

    @Test fun confirmedMemorySplitPreservesManualNotesAndDoesNotTouchChatsOrModels() = runBlocking {
        assertTrue(prepare())
        UserMemoryStore.save(context, "I prefer concise answers.")
        val choices = FirstRunSetupPreferences.load(context).copy(unifiedMemory = false)
        assertTrue(FirstRunSetupPreferences.apply(context, choices, confirmed = true))
        assertFalse(UserMemoryStore.unifiedPreference(context))
        assertEquals("I prefer concise answers.", UserMemoryStore.state.value.documents["local"])
        assertEquals("I prefer concise answers.", UserMemoryStore.state.value.documents["lumo"])
        assertFalse(File(context.noBackupFilesDir, "lumo-chats").exists())
        assertFalse(File(context.noBackupFilesDir, "local-vision").exists())
    }

    @Test fun localOnlyRejectsAnOnlineDefaultBeforeSavingAnything() {
        assertTrue(prepare())
        assertThrows(IllegalArgumentException::class.java) { apply(FirstRunChoices(localOnly = true)) }
        assertTrue(custom().all.isEmpty())
        assertTrue(FirstRunSetupPreferences.pending(context))
    }

    @Test fun choicesSurviveSavedStateSerializationAndKeepIndependentScreenModes() {
        val original = FirstRunChoices(screenMode = ProcessingMode.ONLINE, translationMode = ProcessingMode.LOCAL,
            snapshotSaving = false, memoryLocalRetention = 0, toolbarStrength = 71)
        val bytes = ByteArrayOutputStream().also { output -> ObjectOutputStream(output).use { it.writeObject(original) } }.toByteArray()
        val restored = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() }
        assertEquals(original, restored)
    }

    @Test fun cancellationAfterSavingStartsStillCommitsAllChoicesAndCompletion() = runBlocking {
        assertTrue(prepare())
        lateinit var operation: Job
        var cancelledAtProviderWrite = false
        val isolated = context
        val interrupted = object : ContextWrapper(isolated) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val source = isolated.getSharedPreferences(name, mode)
                if (name != "circle_custom") return source
                return object : SharedPreferences by source {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = source.edit()
                        var isProviderWrite = false
                        return object : SharedPreferences.Editor by editor {
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                                editor.putString(key, value)
                                if (key == "home_chat_provider") isProviderWrite = true
                                return this
                            }
                            override fun apply() {
                                editor.apply()
                                if (isProviderWrite) { cancelledAtProviderWrite = true; operation.cancel() }
                            }
                        }
                    }
                }
            }
        }
        val choices = FirstRunChoices(chatProvider = "local", privacy = true,
            defaultBrowser = false, navigationLabels = false, toolbarHaptic = false)
        operation = launch(start = CoroutineStart.LAZY) { FirstRunSetupPreferences.apply(interrupted, choices) }
        operation.start(); operation.join()
        assertTrue(cancelledAtProviderWrite)
        assertTrue(operation.isCancelled)
        assertEquals(choices, FirstRunSetupPreferences.load(context))
        assertFalse(FirstRunSetupPreferences.pending(context))
    }
}
