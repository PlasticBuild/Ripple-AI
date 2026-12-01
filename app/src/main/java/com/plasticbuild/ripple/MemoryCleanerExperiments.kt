package com.plasticbuild.ripple

import android.content.Context

/** Passive developer preferences only. Reading, restoring or toggling never runs maintenance. */
internal object MemoryCleanerExperiments {
    const val MANUAL_IDLE = "dev_memory_manual_idle_release"
    const val SELECTED_APPS = "dev_memory_selected_apps"
    const val SAMSUNG = "dev_memory_samsung_shortcut"
    const val PACKAGES = "dev_memory_selected_packages"
    val keys: Set<String> = setOf(MANUAL_IDLE, SELECTED_APPS, SAMSUNG, PACKAGES)
    private val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+")

    data class State(val manualIdleRelease: Boolean = false, val selectedApps: Boolean = false,
        val samsungShortcut: Boolean = false, val selectedPackages: Set<String> = emptySet())

    private fun preferences(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    private fun enabled(context: Context, key: String): Boolean = try { preferences(context).getBoolean(key, false) }
        catch (_: ClassCastException) { false }
    private fun set(context: Context, key: String, value: Boolean) {
        if (enabled(context, key) != value) preferences(context).edit().putBoolean(key, value).apply()
    }
    fun manualIdleReleaseEnabled(context: Context) = enabled(context, MANUAL_IDLE)
    fun setManualIdleReleaseEnabled(context: Context, value: Boolean) = set(context, MANUAL_IDLE, value)
    fun selectedAppsEnabled(context: Context) = enabled(context, SELECTED_APPS)
    fun setSelectedAppsEnabled(context: Context, value: Boolean) = set(context, SELECTED_APPS, value)
    fun samsungShortcutEnabled(context: Context) = enabled(context, SAMSUNG)
    fun setSamsungShortcutEnabled(context: Context, value: Boolean) = set(context, SAMSUNG, value)

    internal fun validPackage(value: String, ownPackage: String): Boolean =
        value.length in 3..255 && value != ownPackage && packageName.matches(value)

    fun selectedPackages(context: Context): Set<String> = try {
        val stored = preferences(context).getStringSet(PACKAGES, emptySet()).orEmpty()
        java.util.Collections.unmodifiableSet(stored.filter { validPackage(it, context.packageName) }.toSet())
    } catch (_: ClassCastException) { emptySet() }

    fun setSelectedPackages(context: Context, values: Set<String>) {
        val captured = values.filter { validPackage(it, context.packageName) }.toSet()
        if (selectedPackages(context) != captured) preferences(context).edit().putStringSet(PACKAGES, captured).apply()
    }

    fun state(context: Context) = State(manualIdleReleaseEnabled(context), selectedAppsEnabled(context),
        samsungShortcutEnabled(context), selectedPackages(context))
}
