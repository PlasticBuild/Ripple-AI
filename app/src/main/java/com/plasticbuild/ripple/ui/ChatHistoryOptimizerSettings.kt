package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.WorkspaceStore
import com.plasticbuild.ripple.ChatHistoryOptimizer

@Composable
internal fun ChatHistoryOptimizerSettings() {
    val workspace by WorkspaceStore.state.collectAsStateWithLifecycle()
    key(workspace.active) { ChatHistoryOptimizerSettingsContent() }
}

@Composable
private fun ChatHistoryOptimizerSettingsContent() {
    val context = WorkspaceStore.bound(LocalContext.current)
    var enabled by remember { mutableStateOf(ChatHistoryOptimizer.enabled(context)) }
    val status by ChatHistoryOptimizer.status.collectAsStateWithLifecycle()
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Optimize chat history", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(enabled, onCheckedChange = { enabled = it; ChatHistoryOptimizer.setEnabled(context, it) })
            }
            Text("While charging on Wi-Fi, compress saved history without losing messages. If the local model is installed, prepare shorter context summaries for future replies. Photos, documents and original conversations stay available.")
            Text("Runs on this device and pauses when you open Ripple. Turning this off also stops using cached summaries; saved conversations remain readable.", style = MaterialTheme.typography.bodySmall)
            Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}
