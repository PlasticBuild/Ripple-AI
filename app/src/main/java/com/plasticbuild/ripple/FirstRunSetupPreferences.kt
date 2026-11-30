package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.Serializable

internal data class FirstRunChoices(
    val chatProvider: String = "lumo",
    val modelProfile: String = "lfm3_vl_2b_q4",
    val automaticModel: Boolean = true,
    val screenMode: ProcessingMode = ProcessingMode.LOCAL,
    val fusion: Boolean = false,
    val translationMode: ProcessingMode = screenMode,
    val localOnly: Boolean = false,
    val privacy: Boolean = false,
    val onlineMediaAsk: Boolean = false,
    val localHelper: Boolean = false,
    val onlineHelper: Boolean = false,
    val localCopy: Boolean = true,
    val localTranslate: Boolean = true,
    val onlineCopy: Boolean = true,
    val onlineTranslate: Boolean = true,
    val defaultBrowser: Boolean = false,
    val preload: Boolean = false,
    val backgroundLumo: Boolean = false,
    val snapshotSaving: Boolean = true,
    val snapshotRetention: Int = 30,
    val snapshotAnalysis: Boolean = true,
    val historyRetention: Int = 30,
    val memoryEnabled: Boolean = true,
    val unifiedMemory: Boolean = true,
    val learnLocal: Boolean = true,
    val shareLocal: Boolean = true,
    val learnOnline: Boolean = true,
    val shareOnline: Boolean = true,
    val memoryLocalRetention: Int = 30,
    val memoryOnlineRetention: Int = 30,
    val historyOptimizer: Boolean = true,
    val navigationLabels: Boolean = false,
    val activationHaptic: Boolean = true,
    val activationStrength: Int = 100,
    val toolbarHaptic: Boolean = true,
    val toolbarStrength: Int = 100,
    val drawingHaptic: Boolean = true,
    val drawingStrength: Int = 100,
) : Serializable

/** Decide before the main UI initializes its ordinary preferences. Upgrades are never onboarding. */
internal object FirstRunSetupPreferences {
    private const val PREFS = "first_run_setup"
    private const val ELIGIBLE = "eligible"
    private const val COMPLETE = "complete"
    private val applyLock = Mutex()
    private val previousPreferenceFiles = listOf("circle_custom", "app_prefs", "overlay_prefs", "ui_prefs",
        "privacy_prefs", "OcrSettings", "snapshot_location", "friendly_msg_prefs")
    private val previousPrivateFiles = listOf("lumo-chats", "snapshots", "local-vision", "imported-local-models",
        "ai-providers.json", "user-memory.json")
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    fun prepare(context: Context): Boolean {
        val installed = try { context.packageManager.getPackageInfo(context.packageName, 0) } catch (_: Exception) { null }
        return prepare(context, installed?.firstInstallTime ?: 0L, installed?.lastUpdateTime ?: 0L)
    }

    @Synchronized internal fun prepare(context: Context, firstInstallTime: Long, lastUpdateTime: Long): Boolean {
        val state = prefs(context)
        if (state.getBoolean(COMPLETE, false)) return false
        val freshInstall = firstInstallTime > 0L && firstInstallTime == lastUpdateTime
        if (state.contains(ELIGIBLE)) {
            // A pending dialog can survive process recreation, but never a later APK upgrade.
            if (!freshInstall) state.edit().putBoolean(ELIGIBLE, false).apply()
            return freshInstall && state.getBoolean(ELIGIBLE, false)
        }
        val existingData = previousPreferenceFiles.any { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.isNotEmpty() } ||
            previousPrivateFiles.any { File(context.noBackupFilesDir, it).exists() }
        val eligible = freshInstall && !existingData
        state.edit().putBoolean(ELIGIBLE, eligible).apply()
        return eligible
    }

    fun pending(context: Context): Boolean = prefs(context).let { it.getBoolean(ELIGIBLE, false) && !it.getBoolean(COMPLETE, false) }
    /** Settings offers setup once even on an upgrade that was never eligible for onboarding. */
    fun completed(context: Context): Boolean = prefs(context).getBoolean(COMPLETE, false)

    /** Skip affects only this dialog; it does not materialize or change any AI defaults. */
    @Synchronized fun skip(context: Context) { prefs(context).edit().putBoolean(COMPLETE, true).apply() }

    /** Read current choices without creating defaults, pruning memory, or starting model work. */
    suspend fun load(context: Context): FirstRunChoices = withContext(Dispatchers.IO) {
        val custom = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        val explicitProfile = LocalModelCatalog.migratedSelection(custom.getString("local_ai_model_profile", null))
        val profile = LocalModelManager.profiles.firstOrNull { it.id == explicitProfile }?.id
            ?: if (LocalModelManager.installedModel(context, "quality") != null) "quality" else "lfm3_vl_2b_q4" // Matches the FirstRunChoices default.
        FirstRunChoices(
            chatProvider = LocalAiPreferences.selectedProvider(context), modelProfile = profile,
            automaticModel = LocalModelManager.automatic(context),
            screenMode = ProcessingSettings.preferred(context), fusion = LocalFusion.enabled(context),
            translationMode = ProcessingSettings.translationPreferred(context),
            localOnly = ChatRoutingSettings.localOnly(context), privacy = PrivacyProcessingSettings.enabled(context),
            onlineMediaAsk = OnlineMediaSettings.askEveryTime(context),
            localHelper = AssistantHelpSettings.localEnabled(context), onlineHelper = AssistantHelpSettings.onlineEnabled(context),
            localCopy = ProcessingSettings.aiCopyEnabled(context), localTranslate = ProcessingSettings.aiTranslationEnabled(context),
            onlineCopy = ProcessingSettings.copyEnabled(context), onlineTranslate = ProcessingSettings.translationEnabled(context),
            defaultBrowser = BrowserLinks.useDefault(context), preload = SearchPreloadSettings.enabled(context),
            backgroundLumo = LumoBackgroundSettings.options(context).enabled,
            snapshotSaving = SnapshotStore.enabled(context), snapshotRetention = SnapshotStore.retentionDays(context),
            snapshotAnalysis = SnapshotAnalysisEngine.enabled(context),
            historyRetention = if (ChatHistoryStore.savingEnabled(context)) ChatHistoryStore.retentionDays(context) else RetentionChoices.OFF,
            memoryEnabled = UserMemoryStore.enabled(context), unifiedMemory = UserMemoryStore.unifiedPreference(context),
            learnLocal = UserMemoryStore.learningPreference(context, ChatProvider.LOCAL),
            shareLocal = UserMemoryStore.sharesWith(context, ChatProvider.LOCAL),
            learnOnline = UserMemoryStore.learningPreference(context, ChatProvider.LUMO),
            shareOnline = UserMemoryStore.sharesWith(context, ChatProvider.LUMO),
            memoryLocalRetention = if (UserMemoryStore.retentionEnabled(context, ChatProvider.LOCAL)) UserMemoryStore.retentionDays(context, ChatProvider.LOCAL) else RetentionChoices.OFF,
            memoryOnlineRetention = if (UserMemoryStore.retentionEnabled(context, ChatProvider.LUMO)) UserMemoryStore.retentionDays(context, ChatProvider.LUMO) else RetentionChoices.OFF,
            historyOptimizer = ChatHistoryOptimizer.enabled(context),
            navigationLabels = custom.getBoolean("show_home_navigation_labels", false),
            activationHaptic = FeedbackHaptics.activationEnabled(context), activationStrength = FeedbackHaptics.activationStrengthPercent(context),
            toolbarHaptic = FeedbackHaptics.toolbarEnabled(context), toolbarStrength = FeedbackHaptics.toolbarStrengthPercent(context),
            drawingHaptic = FeedbackHaptics.drawingEnabled(context), drawingStrength = FeedbackHaptics.drawingStrengthPercent(context),
        )
    }

    /** Off retains the old expiry period; re-enabling with a finite period may remove old data. */
    fun needsConfirmation(before: FirstRunChoices, after: FirstRunChoices): Boolean {
        fun retention(previous: Int, next: Int) = previous != next &&
            (next == RetentionChoices.OFF || (next > 0 && (previous <= 0 || next < previous)))
        return before.unifiedMemory != after.unifiedMemory ||
            retention(before.snapshotRetention, after.snapshotRetention) ||
            retention(before.historyRetention, after.historyRetention) ||
            retention(before.memoryLocalRetention, after.memoryLocalRetention) ||
            retention(before.memoryOnlineRetention, after.memoryOnlineRetention)
    }

    /** Changes only explicit preferences. No downloads, capture, upload, or inference starts here. */
    suspend fun apply(context: Context, choices: FirstRunChoices, review: Boolean = false,
        confirmed: Boolean = false, preserveModelDownloads: Boolean = false): Boolean = withContext(Dispatchers.IO) { applyLock.withLock {
        require(LocalModelManager.profiles.any { it.id == choices.modelProfile }) { "Choose an available Local AI model." }
        require(ProviderRegistry.validId(choices.chatProvider)) { "Choose an available assistant." }
        require(RetentionChoices.validDays(choices.snapshotRetention)) { "Choose a valid snapshot retention period." }
        require(listOf(choices.historyRetention, choices.memoryLocalRetention,
            choices.memoryOnlineRetention).all { it in RetentionChoices.stops }) { "Choose a valid retention period." }
        require(listOf(choices.activationStrength, choices.toolbarStrength, choices.drawingStrength).all { it in 0..100 }) { "Vibration strength must be between 0 and 100." }
        if (!review && !pending(context)) return@withLock false
        val before = load(context)
        require(choices.chatProvider == before.chatProvider || choices.chatProvider in setOf("local", "lumo")) {
            "Change other assistant connections in Settings."
        }
        require(!choices.localOnly || (choices.chatProvider == before.chatProvider && before.localOnly) ||
            ChatProvider.fromKey(choices.chatProvider).isLocal) { "Choose Local AI when Local only is on." }
        require(confirmed || !needsConfirmation(before, choices)) { "Confirm the retention or shared-memory changes before saving." }
        // Consent and all input validation are complete. Finish this bounded
        // preference/storage commit if the setup Activity rotates or closes.
        // This section never downloads a model or sends an AI/network request.
        withContext(NonCancellable) {
        // A failed merge (for example an overfull combined document) must leave
        // unrelated settings unchanged. Original chat/photo records are untouched.
        if (choices.unifiedMemory != before.unifiedMemory) UserMemoryStore.setUnified(context, choices.unifiedMemory)
        if (choices.chatProvider != before.chatProvider) LocalAiPreferences.setSelectedProvider(context, choices.chatProvider)
        if (choices.automaticModel != before.automaticModel || !choices.automaticModel && choices.modelProfile != before.modelProfile) {
            if (choices.automaticModel) LocalModelManager.selectAutomatic(context)
            else LocalModelManager.selectProfile(context, choices.modelProfile,
                preserveDownloadQueue = choices.fusion || preserveModelDownloads)
        }
        if (choices.fusion != before.fusion) LocalFusion.setEnabled(context, choices.fusion)
        if (choices.localOnly != before.localOnly) ChatRoutingSettings.setLocalOnly(context, choices.localOnly)
        if (choices.privacy != before.privacy) PrivacyProcessingSettings.setEnabled(context, choices.privacy)
        if (choices.onlineMediaAsk != before.onlineMediaAsk) OnlineMediaSettings.setAskEveryTime(context, choices.onlineMediaAsk)
        if (choices.localHelper != before.localHelper) AssistantHelpSettings.setLocalEnabled(context, choices.localHelper)
        if (choices.onlineHelper != before.onlineHelper) AssistantHelpSettings.setOnlineEnabled(context, choices.onlineHelper)
        if (choices.screenMode != before.screenMode) ProcessingSettings.setPreferred(context, choices.screenMode)
        if (choices.translationMode != before.translationMode) ProcessingSettings.setTranslationPreferred(context, choices.translationMode)
        if (choices.localCopy != before.localCopy) ProcessingSettings.setAiCopyEnabled(context, choices.localCopy)
        if (choices.localTranslate != before.localTranslate) ProcessingSettings.setAiTranslationEnabled(context, choices.localTranslate)
        if (choices.onlineCopy != before.onlineCopy) ProcessingSettings.setCopyEnabled(context, choices.onlineCopy)
        if (choices.onlineTranslate != before.onlineTranslate) ProcessingSettings.setTranslationEnabled(context, choices.onlineTranslate)
        if (choices.defaultBrowser != before.defaultBrowser) BrowserLinks.setUseDefault(context, choices.defaultBrowser)
        if (choices.preload != before.preload) SearchPreloadSettings.setEnabled(context, choices.preload)
        if (choices.backgroundLumo != before.backgroundLumo) LumoBackgroundSettings.setEnabled(context, choices.backgroundLumo)
        if (choices.snapshotAnalysis != before.snapshotAnalysis) SnapshotAnalysisEngine.setEnabled(context, choices.snapshotAnalysis)
        if (choices.historyOptimizer != before.historyOptimizer) ChatHistoryOptimizer.setEnabled(context, choices.historyOptimizer)
        if (choices.memoryEnabled != before.memoryEnabled) UserMemoryStore.setEnabled(context, choices.memoryEnabled)
        if (choices.learnLocal != before.learnLocal) UserMemoryStore.setLearning(context, ChatProvider.LOCAL, choices.learnLocal)
        if (choices.shareLocal != before.shareLocal) UserMemoryStore.setSharing(context, ChatProvider.LOCAL, choices.shareLocal)
        if (choices.learnOnline != before.learnOnline) UserMemoryStore.setLearning(context, ChatProvider.LUMO, choices.learnOnline)
        if (choices.shareOnline != before.shareOnline) UserMemoryStore.setSharing(context, ChatProvider.LUMO, choices.shareOnline)
        if (choices.navigationLabels != before.navigationLabels) context.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("show_home_navigation_labels", choices.navigationLabels).apply()
        if (choices.activationHaptic != before.activationHaptic) FeedbackHaptics.setActivationEnabled(context, choices.activationHaptic)
        if (choices.activationStrength != before.activationStrength) FeedbackHaptics.setActivationStrengthPercent(context, choices.activationStrength)
        if (choices.toolbarHaptic != before.toolbarHaptic) FeedbackHaptics.setToolbarEnabled(context, choices.toolbarHaptic)
        if (choices.toolbarStrength != before.toolbarStrength) FeedbackHaptics.setToolbarStrengthPercent(context, choices.toolbarStrength)
        if (choices.drawingHaptic != before.drawingHaptic) FeedbackHaptics.setDrawingEnabled(context, choices.drawingHaptic)
        if (choices.drawingStrength != before.drawingStrength) FeedbackHaptics.setDrawingStrengthPercent(context, choices.drawingStrength)
        if (choices.snapshotRetention != before.snapshotRetention) {
            SnapshotStore.setRetentionDays(context, choices.snapshotRetention).join()
        }
        if (choices.snapshotSaving != before.snapshotSaving) SnapshotStore.setEnabled(context, choices.snapshotSaving)
        if (choices.historyRetention != before.historyRetention) {
            if (choices.historyRetention == RetentionChoices.OFF) ChatHistoryStore.setSavingEnabled(context, false)
            else { ChatHistoryStore.setRetentionDays(context, choices.historyRetention).join(); ChatHistoryStore.setSavingEnabled(context, true) }
        }
        suspend fun memoryRetention(provider: ChatProvider, old: Int, days: Int) {
            if (old == days) return
            if (days == RetentionChoices.OFF) UserMemoryStore.setRetentionEnabled(context, provider, false)
            else { UserMemoryStore.setRetentionDays(context, provider, days); UserMemoryStore.setRetentionEnabled(context, provider, true) }
        }
        memoryRetention(ChatProvider.LOCAL, before.memoryLocalRetention, choices.memoryLocalRetention)
        memoryRetention(ChatProvider.LUMO, before.memoryOnlineRetention, choices.memoryOnlineRetention)
        prefs(context).edit().putBoolean(COMPLETE, true).apply()
        true
        }
    } }
}
