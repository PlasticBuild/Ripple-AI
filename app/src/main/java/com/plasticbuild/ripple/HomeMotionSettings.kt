package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** These preferences only affect visible home drawing; they never start background work. */
object HomeMotionSettings {
    const val CHAT_BACKGROUND_KEY = "cts_chat_background_motion"
    const val CURVED_PAGER_KEY = "cts_curved_home_pager"
    private fun read(context: Context, key: String, fallback: Boolean) = try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(key, fallback)
    } catch (_: ClassCastException) { fallback }
    fun chatBackgroundEnabled(context: Context) = read(context, CHAT_BACKGROUND_KEY, true)
    fun curvedPagerEnabled(context: Context) = read(context, CURVED_PAGER_KEY, true)
    fun setChatBackgroundEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(CHAT_BACKGROUND_KEY, enabled).apply()
    }
    fun setCurvedPagerEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(CURVED_PAGER_KEY, enabled).apply()
    }
}

data class HomeMotionPreferences(val chatBackground: Boolean, val curvedPager: Boolean)

@Composable
fun rememberHomeMotionPreferences(): HomeMotionPreferences {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    fun current() = HomeMotionPreferences(HomeMotionSettings.chatBackgroundEnabled(context), HomeMotionSettings.curvedPagerEnabled(context))
    var value by remember(context) { mutableStateOf(current()) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in setOf(HomeMotionSettings.CHAT_BACKGROUND_KEY, HomeMotionSettings.CURVED_PAGER_KEY)) value = current()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return value
}

@Composable
fun HomeMotionSettingsControls(enabled: Boolean = true) {
    val context = LocalContext.current
    val preferences = rememberHomeMotionPreferences()
    HomeMotionSwitch("Home background motion",
        "Animate the selected theme across Chat, History and Snapshots.",
        preferences.chatBackground, enabled) { HomeMotionSettings.setChatBackgroundEnabled(context, it) }
    HomeMotionSwitch("Curved page transitions", "Add a curved perspective while swiping between History, Chat and Snapshots. Pages are flat when settled.",
        preferences.curvedPager, enabled) { HomeMotionSettings.setCurvedPagerEnabled(context, it) }
}

@Composable
private fun HomeMotionSwitch(title: String, detail: String, checked: Boolean, enabled: Boolean, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = update).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
            Text(detail, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else .38f))
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}
