package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** An explicit Developer exception. Reading this preference never loads or downloads anything. */
internal object LocalHeterogeneousPreferences {
    const val KEY = "experimental_heterogeneous_automatic"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    /** The overlap answers on GenieX NPU, so it is off whenever GenieX is not built in; the saved choice is kept. */
    fun enabled(context: Context): Boolean = GenieXAvailability.enabled && DeveloperOptions.enabled(context) && try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(KEY, false)
    } catch (_: ClassCastException) { false }
    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled && !GenieXAvailability.enabled) return
        if (!enabled) LocalVisionRuntime.cancelExperimental()
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
        changes.value++
    }
}

/** No performance/quality promise. The extra free-memory floor is conservative policy only. */
internal object LocalHeterogeneousPolicy {
    const val MAX_QUESTION_BYTES = 2048
    const val MAX_INPUT_BYTES = 4096
    const val MIN_AVAILABLE_BYTES = 4608L * 1024 * 1024
    const val MIN_REMAINING_BYTES = 1536L * 1024 * 1024
    private fun resourcesAllow(r: LocalDeviceResources, minimum: Long): Boolean = !r.lowMemory && r.interactive && !r.powerSave &&
        r.thermalStatus < 2 && (r.availableBytes ?: 0L) >= minimum &&
        (r.charging || (r.batteryPercent ?: 0) >= 20)
    fun resourcesAllow(r: LocalDeviceResources): Boolean = resourcesAllow(r, MIN_AVAILABLE_BYTES)
    fun resourcesRemainSafe(r: LocalDeviceResources): Boolean = resourcesAllow(r, MIN_REMAINING_BYTES)
    fun eligible(enabled: Boolean, automatic: Boolean, fusion: Boolean, localTasking: Boolean,
        originalLocal: Boolean, answerPhase: Boolean, deferredMain: Boolean, thinking: Boolean,
        ghost: Boolean, addedPrivateContext: Boolean, visual: Boolean, history: List<LumoMessage>, system: String): Boolean {
        if (!enabled || !automatic || fusion || !localTasking || !originalLocal || !answerPhase ||
            !deferredMain || thinking || ghost || addedPrivateContext || visual || history.size != 1) return false
        val turn = history.single()
        if (turn.role != "user" || turn.attachments.isNotEmpty() || turn.displayText != turn.text || turn.text.isBlank() ||
            turn.selectedTextReference || turn.taskPlan != null || turn.responseRegeneration) return false
        val bytes = turn.text.toByteArray(Charsets.UTF_8).size
        return bytes in 1..MAX_QUESTION_BYTES && bytes + system.toByteArray(Charsets.UTF_8).size <= MAX_INPUT_BYTES
    }
    fun unextendedInput(history: List<LumoMessage>, prompt: String, prepared: SnapshotContextInput): Boolean =
        prepared.history == history && prepared.systemPrompt == prompt
}

/** Captures settings privately; any change revokes the experiment, with no values exported. */
internal class LocalExperimentSettings(context: Context, private val cancel: () -> Unit) : AutoCloseable {
    private val preferences = context.getSharedPreferences("circle_custom", 0)
    private fun snapshot(): Map<String, Any?> = preferences.all.mapValues { (_, value) ->
        if (value is Set<*>) value.toSet() else value
    }
    private val captured = snapshot()
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (snapshot() != captured) cancel()
    }
    init { preferences.registerOnSharedPreferenceChangeListener(listener) }
    fun check() { if (snapshot() != captured) throw CancellationException("Experimental local settings changed") }
    override fun close() { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
}

internal data class LocalExperimentModels(val tasker: ResolvedLocalModel, val answer: ResolvedLocalModel)

internal object LocalHeterogeneousExperiment {
    /** Unsupported capability/input returns before reservation, clients, load or classification. */
    suspend fun models(context: Context): LocalExperimentModels? {
        if (!LocalHeterogeneousPreferences.enabled(context) || !LocalModelManager.automatic(context) ||
            LocalFusion.enabled(context) || !LocalAutomaticTaskingPreferences.enabled(context) ||
            AutomaticTaskingAiPreferences.selection(context) != AutomaticTaskingAi.LocalFast ||
            !GenieXRuntimePack.supportedDevice() || !GenieXRuntimePack.installed(context) ||
            !LocalHeterogeneousPolicy.resourcesAllow(LocalDeviceResources.read(context))) return null
        currentCoroutineContext().ensureActive()
        val fast = LocalModelManager.resolvePreferredRouter(context)
            ?: LocalModelManager.resolveAutomaticFastTasker(context) ?: return null
        val profile = LocalModelCatalog.qwen35Q4Text
        val files = LocalModelManager.installedModel(context, profile.id) ?: return null
        return LocalExperimentModels(fast, ResolvedLocalModel(profile, files, "${profile.id}:${profile.revision}",
            "Experimental Automatic: Fast CPU tasking then Qwen Q4_0 NPU answer", false, LocalModelTask.CHAT))
    }
}
