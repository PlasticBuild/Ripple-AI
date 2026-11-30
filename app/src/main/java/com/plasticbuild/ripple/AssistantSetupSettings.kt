package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.GlassPanel

@Composable
internal fun AssistantSetupSettings(isDefault: Boolean) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val selected = remember(revision) { AssistantPreferences.searchTarget(context) }
    val targets = remember(revision) { AssistantPreferences.availableSearchTargets(context) }
    val issue = remember(revision) { AssistantPreferences.searchTargetIssue(context) }
    GlassPanel(Modifier.fillMaxWidth(), radius = 24) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Phone assistant", style = MaterialTheme.typography.titleMedium)
        Text("The phone assistant starts with Local AI. Its model menu lets you choose another assistant. Explicit search commands use the destination you choose below.", style = MaterialTheme.typography.bodySmall)
        if (isDefault) OutlinedButton(onClick = { AssistantSetup.open(context) }, modifier = Modifier.fillMaxWidth()) {
            Text("Default assistant settings")
        }
        Text("Choose this app in Android’s digital assistant settings. Home gestures and holding the side or power button depend on your phone; button shortcuts may need a separate change in the phone’s settings.", style = MaterialTheme.typography.bodySmall)
        AssistantPreferenceToggle("Listen when opened", "Start on-device dictation when you invoke the phone assistant.",
            remember(revision) { AssistantPreferences.voiceOnLaunch(context) }) { AssistantPreferences.setVoiceOnLaunch(context, it) }
        AssistantPreferenceToggle("Read replies aloud", "Speak new assistant replies with an installed offline voice.",
            remember(revision) { AssistantPreferences.speakReplies(context) }) { AssistantPreferences.setSpeakReplies(context, it) }
        AssistantVoiceSettingsButton()
        // Build 60: Hey Ripple lives in Developer options › Experimental. While it is on, its controls
        // stay here too so listening can always be turned off without unlocking Developer options.
        val wakeWordOn = remember(revision) { WakeWordPreferences.foreground(context) || WakeWordPreferences.background(context) }
        if (wakeWordOn) {
            WakeWordSettings(isDefault)
            Text("Hey Ripple is an experimental Developer option. Turning it off here hides it from this page.", style = MaterialTheme.typography.bodySmall)
        }
        AssistantPreferenceToggle("Phone actions", "Open apps, device settings, Clock, Maps or the dialer for clear requests. You confirm calls in the phone app.",
            remember(revision) { AssistantPreferences.phoneActionsEnabled(context) }) { AssistantPreferences.setPhoneActionsEnabled(context, it) }
        Text("Assistant search destination", style = MaterialTheme.typography.titleSmall)
        targets.forEach { service ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected == service.key, role = Role.RadioButton,
                onClick = { AssistantPreferences.setSearchTarget(context, service.key) }), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected == service.key, onClick = null)
                Spacer(Modifier.width(12.dp))
                Text(service.title, modifier = Modifier.weight(1f))
            }
        }
        issue?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Text("Say ‘search for…’ or ‘look up…’. This is separate from the current chat model and Local AI research-source ranking. Your screen and current assistant conversation are not attached to that search. Online assistants still follow their own saved-memory and approval settings. With Local only on, review the prepared search and tap Send. Enable more choices in Search engines.", style = MaterialTheme.typography.bodySmall)
        Text("Voice input uses bundled Tiny English Whisper by default and works offline. You can download larger English or multilingual speech models in Voice options. Recordings stay in memory and are discarded when listening ends. Offline read aloud uses an installed Android voice. Typing remains available.", style = MaterialTheme.typography.bodySmall)
    }
    }
}

@Composable
private fun AssistantPreferenceToggle(title: String, description: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

internal object AssistantSetup {
    fun open(context: Context) {
        try { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) {
            try { context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) { Toast.makeText(context, "Open Android Settings, then Apps, Default apps, Digital assistant.", Toast.LENGTH_LONG).show() }
        }
    }
}
