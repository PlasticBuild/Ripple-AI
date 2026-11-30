package com.plasticbuild.ripple

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Both choices are opt-in. Enabling one is the only microphone-service authorization here. */
@Composable
internal fun WakeWordSettings(isDefault: Boolean) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var revision by remember { mutableIntStateOf(0) }
    var pendingBackground by remember { mutableStateOf<Boolean?>(null) }
    var issue by remember { mutableStateOf<String?>(null) }
    val state by WakeWordRuntime.state.collectAsState()
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (WakeWordPreferences.relevant(key)) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val foreground = remember(revision) { WakeWordPreferences.foreground(context) }
    val background = remember(revision) { WakeWordPreferences.background(context) }
    fun enable(closed: Boolean) {
        if (closed && !WakeWordRuntime.defaultAssistant(context)) {
            issue = "Choose Ripple as your phone’s default assistant first."
            return
        }
        if (!WakeWordRuntime.microphoneAllowed(context)) {
            issue = "Allow microphone access to use Hey Ripple."
            return
        }
        issue = null
        if (closed) WakeWordPreferences.setBackground(context, true) else WakeWordPreferences.setForeground(context, true)
        WakeWordRuntime.preferencesChanged(context)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val closed = pendingBackground
        pendingBackground = null
        if (closed != null) enable(closed)
    }
    fun change(closed: Boolean, value: Boolean) {
        if (!value) {
            if (closed) WakeWordPreferences.setBackground(context, false) else WakeWordPreferences.setForeground(context, false)
            WakeWordRuntime.preferencesChanged(context)
            issue = null
            return
        }
        if (closed && !isDefault) { issue = "Choose Ripple as your phone’s default assistant first."; return }
        if (WakeWordRuntime.microphoneAllowed(context)) enable(closed)
        else {
            pendingBackground = closed
            permission.launch(buildList {
                add(Manifest.permission.RECORD_AUDIO)
            }.toTypedArray())
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Hey Ripple · experimental", style = MaterialTheme.typography.titleSmall)
        Text("Optional on-device wake listening uses the microphone and may use extra battery. Say ‘Hey Ripple’ to open the assistant, or resume it when muted. Background listening can hear you while locked; unlock before the assistant opens. It pauses during calls, in battery saver and while the assistant is listening or responding. Android keeps its microphone and active-service indicators. Notification dismissal does not turn listening off.",
            style = MaterialTheme.typography.bodySmall)
        WakeWordToggle("Listen while Ripple is open", foreground) { change(false, it) }
        WakeWordToggle("Listen while Ripple is closed", background) { change(true, it) }
        if (foreground || background) Text(state.status, style = MaterialTheme.typography.bodySmall)
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (foreground || background) TextButton(onClick = {
            runCatching { context.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, WakeWordService.CHANNEL)) }
        }) { Text("Manage quiet service notification") }
        if (foreground || background) TextButton(onClick = {
            WakeWordPreferences.disable(context)
            WakeWordRuntime.preferencesChanged(context)
        }) { Text("Stop listening") }
    }
}

@Composable
private fun WakeWordToggle(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}
