package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Opt-in, request-bound reclamation of an idle Ripple model. Never kills another app or clears saved data. */
internal object LocalAiRamPreparation {
    private const val KEY = "local_ai_prepare_ram"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    data class Observation(val beforeBytes: Long?, val afterBytes: Long?)
    private val observations = MutableStateFlow<Observation?>(null)
    val observation = observations.asStateFlow()

    fun enabled(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(KEY, false)
    } catch (_: ClassCastException) { false }

    fun setEnabled(context: Context, value: Boolean) {
        if (enabled(context) == value) return
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, value).apply()
        if (!value) observations.value = null
        changes.value++
    }

    fun availableBytes(context: Context): Long? = runCatching {
        ActivityManager.MemoryInfo().also {
            requireNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(it)
        }.availMem.takeIf { it > 0L }
    }.getOrNull()

    /** Caller holds the runtime mutex; release must join the idle worker before returning true. */
    internal suspend fun reclaim(enabled: Boolean, sameModel: Boolean, idle: Boolean,
        readAvailable: () -> Long?, release: suspend () -> Boolean): Observation? {
        if (!enabled || sameModel || !idle) return null
        currentCoroutineContext().ensureActive()
        val before = readAvailable()
        if (!release()) return null
        currentCoroutineContext().ensureActive()
        // These are whole-device samples, not a claim that their difference was freed by Ripple.
        return Observation(before, readAvailable()).also { observations.value = it }
    }
}
