package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/** One visible user send may share relevant notes under the Brave sharing preference.
 * Saved opt-outs and request consent remain authoritative; Ghost never shares notes. */
internal object BraveWebsiteMemory {
    internal class Reference internal constructor(val text: String, private val current: () -> Unit) {
        fun requireCurrent() = current()
    }

    suspend fun <T> withReference(context: Context, query: String, ghost: Boolean, purpose: BraveWebsitePurpose,
        userSend: Boolean, block: suspend (Reference?) -> T): T {
        if (ghost || GhostOnlinePolicy.active() || !userSend ||
            purpose !in setOf(BraveWebsitePurpose.ANSWER, BraveWebsitePurpose.CHAT_PHOTO)) return block(null)
        val content = WorkspaceStore.bound(context)
        if (!WorkspaceStore.isSelected(content)) throw CancellationException("The workspace changed before sharing saved memory.")
        if (!UserMemoryStore.enabled(content) || !UserMemoryStore.sharesWith(content, ChatProvider.BRAVE)) return block(null)
        val owner = currentCoroutineContext()[Job] ?: throw CancellationException("This memory request has no owner.")
        val guard = Guard(content, owner)
        guard.start()
        try {
            guard.requireCurrent()
            val revision = UserMemoryStore.referenceRevision(content)
            val text = UserMemoryStore.prompt(content, query, 2_000, ChatProvider.BRAVE)
            fun current() {
                guard.requireCurrent()
                if (UserMemoryStore.referenceRevision(content) != revision)
                    throw CancellationException("Saved memory changed. Send again to share the current notes.")
            }
            current()
            if (text.isBlank()) { guard.close(); return block(null) }
            return block(Reference(text, ::current))
        } finally { guard.close() }
    }

    private class Guard(private val content: Context, private val owner: Job) {
        private val preferences = WorkspaceStore.preferences(content)
        private val global = WorkspaceStore.base(content).getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        private var closed = false
        @Volatile private var revoked = false
        private val watch = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == null || changed === preferences && key in MEMORY_KEYS || changed === global && key in WORKSPACE_KEYS) {
                // Any relevant change retires the captured grant, including a fast OFF→ON.
                revoked = true
                owner.cancel(CancellationException("Saved memory sharing changed. Send again to use the current choice."))
            }
        }
        fun start() {
            preferences.registerOnSharedPreferenceChangeListener(watch)
            if (global !== preferences) global.registerOnSharedPreferenceChangeListener(watch)
        }
        fun requireCurrent() {
            if (closed || revoked || !owner.isActive || !WorkspaceStore.isSelected(content) ||
                !UserMemoryStore.enabled(content) || !UserMemoryStore.sharesWith(content, ChatProvider.BRAVE))
                throw CancellationException("Saved memory sharing is no longer allowed. Nothing more was sent.")
        }
        fun close() {
            if (closed) return
            closed = true
            preferences.unregisterOnSharedPreferenceChangeListener(watch)
            if (global !== preferences) global.unregisterOnSharedPreferenceChangeListener(watch)
        }
    }
    private val MEMORY_KEYS = setOf("user_memory_enabled", "user_memory_share_ask_brave")
    private val WORKSPACE_KEYS = setOf(WorkspaceStore.ENABLED_KEY, "workspace_selected_id")
}
