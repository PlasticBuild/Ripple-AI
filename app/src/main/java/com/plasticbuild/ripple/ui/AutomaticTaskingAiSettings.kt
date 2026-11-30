package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.*
import kotlinx.coroutines.CancellationException

@Composable
internal fun AutomaticTaskingAiSettings(automatic: Boolean) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    var revision by remember(context) { mutableIntStateOf(0) }
    var expanded by remember(context) { mutableStateOf(false) }
    var error by remember(context) { mutableStateOf<String?>(null) }
    LaunchedEffect(context) {
        try { ProviderRegistry.refresh(context) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Online assistant choices could not be read. Fast remains available when installed." }
    }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in setOf(LocalAutomaticTaskingPreferences.KEY, AutomaticTaskingAiPreferences.KEY)) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val enabled = remember(context, revision) { LocalAutomaticTaskingPreferences.enabled(context) }
    val selection = remember(context, revision) { AutomaticTaskingAiPreferences.selection(context) }
    val choices = remember(records) { AutomaticTaskingAiPolicy.choices(records) }
    val selected = choices.firstOrNull { it.selection == selection }
    LaunchedEffect(automatic, enabled) { if (!automatic || !enabled) expanded = false }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().testTag("local-automatic-tasking")
            .toggleable(enabled, enabled = automatic, role = Role.Switch) {
                LocalAutomaticTaskingPreferences.setEnabled(context, it)
            }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Automatic task routing", style = MaterialTheme.typography.titleMedium)
                Text("Assess plain-text Automatic requests before choosing their answer model. Dedicated actions still use their direct routes. On by default; the extra step can take longer.", style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(12.dp))
            Switch(enabled, onCheckedChange = null, enabled = automatic)
        }
        Text("Tasking AI", style = MaterialTheme.typography.titleMedium)
        Box {
            OutlinedButton(onClick = { expanded = !expanded }, enabled = automatic && enabled,
                modifier = Modifier.fillMaxWidth().testTag("automatic-tasking-ai")) {
                Text(selected?.title ?: "Selected assistant unavailable")
            }
            DropdownMenu(expanded = expanded && automatic && enabled, onDismissRequest = { expanded = false }) {
                choices.forEach { choice ->
                    DropdownMenuItem(text = { Text(choice.title) }, onClick = {
                        AutomaticTaskingAiPreferences.setSelection(context, choice.selection, records)
                        expanded = false; error = null
                    }, modifier = Modifier.testTag("automatic-tasking-choice-" + when (val value = choice.selection) {
                        AutomaticTaskingAi.LocalFast -> "fast"
                        is AutomaticTaskingAi.Online -> value.providerId
                    }))
                }
            }
        }
        Text("Fast, the smallest local model, is the default. It must already be installed; nothing is downloaded automatically. Choosing an online assistant only prepares a choice: each request still needs permission. Local only and Ghost suppress online tasking. An unavailable or refused assistant is not replaced with another online provider.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("This changes Automatic interpretation only. Manual models, Fusion, imported models, dedicated tools and the final answer's assistant are unchanged.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!automatic) Text("Select Automatic in single-model mode to use this setting.", style = MaterialTheme.typography.labelSmall)
        if (selected == null) Text("Choose an available tasking AI. Your saved choice has not been erased.", style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
