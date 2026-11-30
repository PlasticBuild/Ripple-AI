package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*

/** A single explicit screen-tool choice, never a saved default or a chat/helper grant. */
internal class ScreenOnlineConsent(
    val providerId: String,
    val translation: Boolean,
    val source: String,
    val target: String,
    val selection: String?,
) {
    private var claimed = false
    fun matches(provider: String, input: String, output: String, text: String?): Boolean =
        providerId == provider && source == input && target == output && selection == text
    fun claim(): Boolean = if (claimed) false else { claimed = true; true }
}

/** Capability stays inside one coroutine tree and is checked immediately before transport. */
internal object ScreenOnlinePolicy {
    private class Permission(val provider: String, val copy: Boolean, val translate: Boolean, val selection: String?) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Permission>
    }

    suspend fun requireAllowed(context: Context, provider: String, copy: Boolean = false,
        translate: Boolean = false, selection: String? = null) {
        currentCoroutineContext().ensureActive()
        val permit = currentCoroutineContext()[Permission]
        if (permit != null && (permit.provider != provider || (copy && !permit.copy) ||
                (translate && !permit.translate) || permit.selection != selection))
            throw IOException("This screen request changed. Choose Send again for the current content.")
        if (ChatRoutingSettings.localOnly(context) && permit == null)
            throw IOException("Local only is on. Choose Send in this tool to send the current content once.")
    }

    suspend fun <T> run(context: Context, provider: String, copy: Boolean, translate: Boolean,
        selection: String? = null, explicit: Boolean = false, block: suspend () -> T): T = coroutineScope {
        val owner = currentCoroutineContext()[Job]!!
        val prefs = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        val initial = ChatRoutingSettings.localOnly(context)
        if (initial && !explicit) throw IOException("Local only is on. Choose Send for the current content.")
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ChatRoutingSettings.LOCAL_ONLY_KEY)
                owner.cancel(CancellationException("Local only changed. Send again with the new policy."))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            if (initial != ChatRoutingSettings.localOnly(context)) throw CancellationException("Local only changed")
            if (explicit) withContext(Permission(provider, copy, translate, selection)) {
                requireAllowed(context, provider, copy, translate, selection); block()
            } else { requireAllowed(context, provider, copy, translate, selection); block() }
        } finally { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
