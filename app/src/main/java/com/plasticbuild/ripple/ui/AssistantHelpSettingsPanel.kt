package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.plasticbuild.ripple.AssistantHelpSettings
import com.plasticbuild.ripple.OnlineSource
import com.plasticbuild.ripple.OnlineSourceSettings
import com.plasticbuild.ripple.PrivacyProcessingSettings
import com.plasticbuild.ripple.ProviderKind
import com.plasticbuild.ripple.ProviderRegistry

@Composable
internal fun AssistantHelpSettingsPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connections by ProviderRegistry.records.collectAsState()
    var revision by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf(AssistantHelpSettings.LOCAL_KEY, AssistantHelpSettings.ONLINE_KEY, AssistantHelpSettings.ASK_ONLINE_KEY,
                    AssistantHelpSettings.PROVIDER_KEY, PrivacyProcessingSettings.KEY) + OnlineSourceSettings.keys) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val privacy = remember(revision) { PrivacyProcessingSettings.enabled(context) }
    val local = remember(revision) { AssistantHelpSettings.localEnabled(context) }
    val online = remember(revision) { AssistantHelpSettings.onlineEnabled(context) }
    val askOnline = remember(revision) { AssistantHelpSettings.askBeforeOnline(context) }
    val selected = remember(revision) { AssistantHelpSettings.onlineProvider(context) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Multi model mode", style = MaterialTheme.typography.titleLarge)
            Text("Let local and online assistants help each other. Fusion chooses among installed local models; Multi model controls cooperation with an online assistant.", style = MaterialTheme.typography.bodyMedium)
            Text("Cooperation", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Local help for online chats", style = MaterialTheme.typography.titleMedium)
                    Text(if (privacy) "Your default sharing choice uses local descriptions. Original files stay on this device."
                        else "An online assistant can ask an installed Local AI model to inspect the latest attached files.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(local || privacy, { AssistantHelpSettings.setLocalEnabled(context, it) }, enabled = !privacy)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Online help for local chats", style = MaterialTheme.typography.titleMedium)
                    Text("Let Local AI ask the chosen online assistant when useful, following the consent choice below and your Online photo sharing choice. API charges may apply.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(online, { AssistantHelpSettings.setOnlineEnabled(context, it) })
            }
            HorizontalDivider()
            Text("Online consent", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Ask before online help or Brave text", style = MaterialTheme.typography.titleMedium)
                    Text("Approve the chosen helper once per conversation and review each Brave AI text request. Turning this off allows helpers and current Brave text without another popup. It does not share prior chat or attachments. Ghost still asks each time; turning this back on revokes earlier approvals. Local only still blocks online helpers.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(askOnline, { AssistantHelpSettings.setAskBeforeOnline(context, it) })
            }
            Box {
                OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Online helper: ${connections.firstOrNull { it.id == selected.key }?.title ?: "Unavailable — choose a replacement"}", Modifier.weight(1f))
                    Icon(Icons.Default.ArrowDropDown, "Choose online helper", Modifier.size(24.dp))
                }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    connections.filter { it.enabled && it.kind != ProviderKind.LOCAL }.forEach { connection ->
                        DropdownMenuItem(text = { Text(connection.title) }, onClick = {
                            expanded = false
                            scope.launch {
                                try { AssistantHelpSettings.setOnlineProvider(context, connection.provider); error = null }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.message ?: "This helper is unavailable." }
                            }
                        })
                    }
                }
            }
            Text("You can say “Check online…” for one request without enabling automatic cooperation. Choosing a helper or Fusion never grants permission to upload.", style = MaterialTheme.typography.bodySmall)
            Text("Helpers provide one bounded, read-only second opinion. Internal exchanges stay hidden. They cannot change settings or ask another helper; missing models and connections are never installed or replaced automatically.", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
