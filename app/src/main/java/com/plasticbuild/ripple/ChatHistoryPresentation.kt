package com.plasticbuild.ripple

import android.content.Context

object ChatOrigin {
    const val APP = "app"
    const val SCREEN = "screen"
    const val ASSISTANT = "assistant"
    const val LEGACY = "legacy"
    fun valid(value: String) = value in setOf(APP, SCREEN, ASSISTANT, LEGACY)
    fun title(value: String) = when (value) {
        SCREEN -> "Screen search"
        ASSISTANT -> "Assistant"
        LEGACY -> "Earlier chats"
        else -> "App"
    }
}

internal data class ChatHistoryGroup(val key: String, val title: String?, val chats: List<ChatSummary>)
internal object ChatHistoryPresentation {
    private const val GROUPED = "chat_history_categorized"
    fun categorized(context: Context) = WorkspaceStore.preferences(context).getBoolean(GROUPED, false)
    fun setCategorized(context: Context, value: Boolean) { WorkspaceStore.editPreferences(context) { it.putBoolean(GROUPED, value) } }
    fun groups(chats: List<ChatSummary>, categorized: Boolean): List<ChatHistoryGroup> {
        val sorted = chats.sortedByDescending { it.updatedAt }
        val pinned = sorted.filter { it.pinned }.takeIf { it.isNotEmpty() }
            ?.let { listOf(ChatHistoryGroup("pinned", "Pinned", it)) }.orEmpty()
        val unpinned = sorted.filterNot { it.pinned }
        if (!categorized) return pinned + listOf(ChatHistoryGroup("all", null, unpinned))
        return pinned + listOf(ChatOrigin.APP, ChatOrigin.SCREEN, ChatOrigin.ASSISTANT, ChatOrigin.LEGACY).mapNotNull { origin ->
            unpinned.filter { it.origin == origin }.takeIf { it.isNotEmpty() }?.let { ChatHistoryGroup(origin, ChatOrigin.title(origin), it) }
        }
    }
    fun providerLabel(id: String, providers: List<ProviderRecord>): String = providers.firstOrNull { it.id == id }?.title
        ?: when (id) { "local" -> "Local AI"; "lumo" -> "Lumo"; else -> "Unavailable assistant · ${id.takeLast(6)}" }
}
