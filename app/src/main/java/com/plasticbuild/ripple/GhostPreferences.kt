package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Persists the default for fresh chats, never the contents or identity of a Ghost chat. */
internal object GhostPreferences {
    const val KEY = "keep_ghost_mode_on"
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()

    fun keepOn(context: Context): Boolean = WorkspaceStore.base(context)
        .getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getBoolean(KEY, false)

    @Synchronized fun setKeepOn(context: Context, enabled: Boolean) {
        val preferences = WorkspaceStore.base(context).getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        if (preferences.contains(KEY) && preferences.getBoolean(KEY, false) == enabled) return
        preferences.edit().putBoolean(KEY, enabled).apply()
        changes.value++
    }
}
