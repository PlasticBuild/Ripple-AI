package com.plasticbuild.ripple

import android.content.Context

/** Workspace-owned consent, independent of delayed history writes and model callbacks. */
internal object ChatLearningPolicy {
    private const val KEY = "chat_learning_excluded_"
    private val gate = Any()
    private val revisions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun key(context: Context, id: String) = WorkspaceStore.base(context).noBackupFilesDir.absolutePath + ":" + WorkspaceStore.id(context).value + ":" + id
    fun revision(context: Context, id: String) = revisions[key(context, id)] ?: 0L

    fun excluded(context: Context, id: String): Boolean =
        WorkspaceStore.preferences(context).getBoolean(KEY + id, false)

    /** A copied chat can carry exclusion, but an explicit newer allow always wins. */
    fun initializeExcluded(context: Context, id: String) = synchronized(gate) {
        if (!WorkspaceStore.preferences(context).contains(KEY + id)) setExcluded(context, id, true)
    }

    fun setExcluded(context: Context, id: String, excluded: Boolean) = synchronized(gate) {
        require(runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false))
        WorkspaceStore.editPreferences(context) { it.putBoolean(KEY + id, excluded) }
        revisions.compute(key(context, id)) { _, old -> (old ?: 0L) + 1L }
        Unit
    }

    /** The consent recheck and disk commit share the same gate as exclusion. */
    fun <T> commitIfAllowed(context: Context, id: String, acceptedRevision: Long, blocked: T, commit: () -> T): T = synchronized(gate) {
        if (excluded(context, id) || revision(context, id) != acceptedRevision) blocked else commit()
    }
}
