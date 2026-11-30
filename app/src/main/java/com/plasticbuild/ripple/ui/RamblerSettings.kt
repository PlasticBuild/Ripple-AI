package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.RamblerMode
import com.plasticbuild.ripple.RamblerPreferences

/** Passive experimental preference controls; no model loading, download or preprocessing here. */
@Composable
internal fun RamblerSettings() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var mode by remember(context) { mutableStateOf(RamblerPreferences.capture(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == RamblerPreferences.KEY) mode = RamblerPreferences.capture(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        mode = RamblerPreferences.capture(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Column(Modifier.fillMaxWidth().testTag("rambler-settings"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Rambler mode", style = MaterialTheme.typography.titleMedium)
        Text("Off by default. Optionally prepare an eligible Local AI or Fusion text request with the installed Fast model before the answer model runs. Missing Fast skips preparation without downloading it. Always applies only to eligible requests; very large inputs also skip preparation. Long messages, handoffs or long replies also permits this cleanup for an expected long answer when Thinking mode was on as the request was accepted.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            RamblerMode.entries.forEach { choice ->
                Row(Modifier.fillMaxWidth().testTag("rambler-mode-${choice.storageValue}")
                    .selectable(selected = mode == choice, role = Role.RadioButton, onClick = {
                        RamblerPreferences.setMode(context, choice)
                        mode = choice
                    }).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = mode == choice, onClick = null)
                    Text(choice.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Text("Original chat messages, requested answer scope and output limits stay unchanged. This preparation does not shorten long replies or start continuations; it only removes verified dispensable prompt spans. Attachments, quoted or code content, saved-memory references, app actions, online replies and helper requests keep their existing paths. An extra model pass or loading Fast and then reloading your chosen model can make a reply slower. Speed and answer-quality effects are unverified. Changes apply to the next eligible request.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
