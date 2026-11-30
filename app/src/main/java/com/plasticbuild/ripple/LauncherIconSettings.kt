package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.plasticbuild.ripple.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

internal enum class LauncherIconChoice(val id: String, val title: String, val alias: String, val resource: Int) {
    // Retain the default component/id so existing installed launcher entries receive the new mark.
    LIQUID("liquid", "Ripple", "launcher.LiquidRipple", R.mipmap.ic_launcher),
    SPLASH("splash", "Liquid splash", "launcher.RippleSplash", R.mipmap.ic_launcher_splash),
    // Kept as a disabled migration target so upgrades can retire an already selected old alias.
    RINGS("rings", "Ripple rings", "launcher.RippleRings", R.mipmap.ic_launcher_rings),
    CLASSIC("classic", "Classic search", "launcher.ClassicSearch", R.mipmap.ic_launcher_classic);

    fun component(context: Context) = ComponentName(context.packageName, "${context.packageName}.$alias")
    companion object {
        val choices = listOf(LIQUID, SPLASH, CLASSIC)
    }
}

/** Launcher component state is authoritative; preferences only resolve an interrupted legacy switch. */
internal object LauncherIconSettings {
    internal const val KEY = "launcher_icon_choice"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    private fun enabled(context: Context, choice: LauncherIconChoice): Boolean =
        when (context.packageManager.getComponentEnabledSetting(choice.component(context))) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> choice == LauncherIconChoice.LIQUID
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }

    @Synchronized
    fun current(context: Context): LauncherIconChoice {
        val active = LauncherIconChoice.choices.filter { enabled(context, it) }
        if (active.size == 1) return active.single()
        val savedId = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getString(KEY, null)
        val saved = LauncherIconChoice.choices.firstOrNull { it.id == savedId }
        return active.firstOrNull { it == saved } ?: active.firstOrNull() ?: saved ?: LauncherIconChoice.LIQUID
    }

    /** Repairs a process interruption between the two enable-first calls required on Android 10–12. */
    @Synchronized
    fun reconcile(context: Context) {
        val choice = current(context)
        val savedId = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getString(KEY, null)
        if (LauncherIconChoice.entries.filter { enabled(context, it) } != listOf(choice) || savedId == LauncherIconChoice.RINGS.id)
            select(context, choice)
    }

    @Synchronized
    fun select(context: Context, choice: LauncherIconChoice) {
        require(choice in LauncherIconChoice.choices) { "Choose an available app icon." }
        val previous = current(context)
        val manager = context.packageManager
        fun setOne(item: LauncherIconChoice, active: Boolean) {
            manager.setComponentEnabledSetting(item.component(context), if (active)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP)
        }
        if (LauncherIconChoice.entries.filter { enabled(context, it) } != listOf(choice)) {
            try {
                LauncherIconSwitch.apply(choice, Build.VERSION.SDK_INT >= 33, ::setOne) {
                    if (Build.VERSION.SDK_INT >= 33) AtomicAliases.select(context, choice)
                }
                check(LauncherIconChoice.entries.filter { enabled(context, it) } == listOf(choice))
            } catch (error: Exception) {
                // Never disable the new icon until the old one is known to be available again.
                runCatching { setOne(previous, true) }
                if (enabled(context, previous)) LauncherIconChoice.entries.filter { it != previous }.forEach {
                    runCatching { setOne(it, false) }
                }
                changes.value++
                throw IOException("The launcher couldn't change the icon. Your app is still available; try again.", error)
            }
        }
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putString(KEY, choice.id).apply()
        // App-drawer aliases and old launcher-added tiles are different things.
        // Only our explicitly pinned home shortcut can be updated safely here.
        runCatching { LauncherHomeShortcut.updatePinned(context, choice) }.onFailure {
            android.util.Log.w("RippleHomeIcon", "Pinned icon update is unavailable; the selected app-drawer icon remains active", it)
        }
        changes.value++
    }

    @RequiresApi(33)
    private object AtomicAliases {
        fun select(context: Context, choice: LauncherIconChoice) {
            context.packageManager.setComponentEnabledSettings(LauncherIconChoice.entries.map {
                PackageManager.ComponentEnabledSetting(it.component(context), if (it == choice)
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP)
            })
        }
    }
}

/** Kept independent of PackageManager so failure/order invariants can be exercised without a launcher. */
internal object LauncherIconSwitch {
    fun apply(choice: LauncherIconChoice, atomic: Boolean,
        setOne: (LauncherIconChoice, Boolean) -> Unit, setAll: () -> Unit) {
        if (atomic) setAll()
        else {
            setOne(choice, true)
            LauncherIconChoice.entries.filter { it != choice }.forEach { setOne(it, false) }
        }
    }
}
