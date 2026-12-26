package com.plasticbuild.ripple

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Appearance preference only: never starts an Activity, service, model or capture. */
object InterfaceAnimations {
    const val KEY = "cts_interface_animations"
    @JvmStatic fun enabled(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(KEY, true) ?: true
    } catch (_: ClassCastException) { true }

    @JvmStatic fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }
}

/** Effective permission, not merely the saved switch. Functional navigation stays available. */
// Focus, power and lifecycle changes should invalidate only motion consumers.
val LocalInterfaceAnimations = compositionLocalOf { false }

internal object InterfaceMotionPolicy {
    fun allowed(enabled: Boolean, resumed: Boolean, focused: Boolean, visible: Boolean,
        powerSave: Boolean, systemAnimations: Boolean, active: Boolean = true): Boolean =
        enabled && resumed && focused && visible && !powerSave && systemAnimations && active
}

/** One event-driven observer set per theme host. There is no polling while hidden. */
@Composable
fun rememberInterfaceAnimations(): Boolean {
    val context = LocalContext.current
    val app = context.applicationContext
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    val motionScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var enabled by remember(context) { mutableStateOf(InterfaceAnimations.enabled(context)) }
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var powerSave by remember(app) { mutableStateOf(app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) }
    var systemAnimations by remember(app) { mutableStateOf(systemAnimationsEnabled(app)) }
    DisposableEffect(app, context, prefs, lifecycle) {
        fun refreshSystem() {
            powerSave = app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
            systemAnimations = systemAnimationsEnabled(app)
        }
        val preference = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == InterfaceAnimations.KEY || key == null) enabled = InterfaceAnimations.enabled(context)
        }
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (resumed) refreshSystem()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { refreshSystem() }
        }
        val scaleObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { refreshSystem() }
        }
        prefs.registerOnSharedPreferenceChangeListener(preference)
        lifecycle.addObserver(observer)
        ContextCompat.registerReceiver(app, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, scaleObserver)
        enabled = InterfaceAnimations.enabled(context)
        refreshSystem()
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(preference)
            lifecycle.removeObserver(observer)
            app.unregisterReceiver(receiver)
            app.contentResolver.unregisterContentObserver(scaleObserver)
        }
    }
    return InterfaceMotionPolicy.allowed(enabled, resumed, window.isWindowFocused,
        view.isAttachedToWindow && view.windowVisibility == android.view.View.VISIBLE,
        powerSave, systemAnimations && (motionScale?.scaleFactor ?: 1f) > 0f)
}

private fun systemAnimationsEnabled(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f &&
        ValueAnimator.areAnimatorsEnabled()

/**
 * Transient-surface gate for dialogs and previews. An opening dialog takes
 * window focus from its host, so the live policy in [rememberInterfaceAnimations]
 * reads false before the entrance can run. Gate once per composition on the
 * saved preference, Battery Saver and the system animator state instead.
 */
@Composable
fun rememberTransientAnimations(): Boolean {
    val context = LocalContext.current
    val app = context.applicationContext
    return remember(app) {
        InterfaceAnimations.enabled(app) &&
            app.getSystemService(PowerManager::class.java)?.isPowerSaveMode != true &&
            systemAnimationsEnabled(app)
    }
}

/** Saved master choice for settings; independent of focus, Battery Saver and visibility. */
@Composable
internal fun rememberInterfaceAnimationPreference(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var enabled by remember(context) { mutableStateOf(InterfaceAnimations.enabled(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == InterfaceAnimations.KEY || key == null) enabled = InterfaceAnimations.enabled(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

@Composable
fun InterfaceAnimationToggle(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val enabled = rememberInterfaceAnimationPreference()
    Row(modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) {
        InterfaceAnimations.setEnabled(context, it)
    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Enable animations", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(3.dp))
            Text("Control interface transitions and decorative motion. Home effects keep their saved choices while this is off. Motion also pauses when hidden, with Battery Saver, or when system animations are off.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(enabled, onCheckedChange = null)
    }
}
