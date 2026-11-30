package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.DebugDiagnostics
import com.plasticbuild.ripple.DiagnosticJournal
import kotlinx.coroutines.launch

@Composable
internal fun DebugDiagnosticsSettings() {
    val context = LocalContext.current
    val status by DebugDiagnostics.status.collectAsState()
    val scope = rememberCoroutineScope()
    var reviewing by remember { mutableStateOf(false) }
    var description by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<DebugDiagnostics.Preview?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context) { DebugDiagnostics.initialize(context) }
    LaunchedEffect(status.enabled, status.privateBlocked) {
        if (!status.enabled || status.privateBlocked) { reviewing = false; description = ""; preview = null }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text("Debug mode", style = MaterialTheme.typography.titleMedium)
                Text("Off by default. Record limited app lifecycle and Local AI event codes to help reproduce a problem. No chat content or raw logs are collected.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(status.enabled, onCheckedChange = { DebugDiagnostics.setEnabled(context, it) })
        }
        if (status.enabled) {
            Text(if (status.privateBlocked) "Paused while a Ghost chat is open. Recording and report sharing are blocked."
                else if (status.recording) "Recording · ${status.events}/${DiagnosticJournal.MAX_EVENTS} recent events"
                else "Stopped · ${status.events} recent events retained")
            Text("Reports stay on this device until you review and choose Share. Disable or Clear removes the owned diagnostic files. A previous export cannot be recalled.", style = MaterialTheme.typography.bodySmall)
            Text("Retains recent checkpoints across ordinary app restarts. This is not a native crash collector; it does not diagnose a missing end event.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !status.privateBlocked, onClick = { DebugDiagnostics.setRecording(context, !status.recording) }) { Text(if (status.recording) "Stop" else "Start") }
                OutlinedButton(onClick = { DebugDiagnostics.clear(context); preview = null; description = "" }) { Text("Clear") }
                Button(enabled = !status.privateBlocked && status.events > 0, onClick = { reviewing = true; preview = null; description = "" }) { Text("Review report") }
            }
            if (status.storageUnavailable) Text("Diagnostic storage is unavailable. Recording never interrupts an app request.", style = MaterialTheme.typography.bodySmall)
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (reviewing && status.enabled && !status.privateBlocked) AlertDialog(
        onDismissRequest = { reviewing = false; preview = null; description = "" },
        title = { Text("Review diagnostic report") },
        text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Only the preview below will be shared. Your optional description is separate from automatic data; do not include private information you do not want to share.")
            OutlinedTextField(description, { value ->
                description = value.filter { !it.isISOControl() || it == '\n' || it == '\t' }.take(DiagnosticJournal.MAX_DESCRIPTION_CHARS)
                preview = null
            }, label = { Text("Optional issue description") }, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { preview = DebugDiagnostics.preview(context, description) }) { Text("Preview") }
            preview?.let { Text(it.text, style = MaterialTheme.typography.bodySmall) }
        } },
        confirmButton = { TextButton(enabled = preview != null, onClick = {
            val exact = preview ?: return@TextButton
            scope.launch {
                message = try { if (DebugDiagnostics.share(context, exact)) "System share opened." else "Report unavailable. Review it again." }
                    catch (_: Exception) { "The system share could not open." }
                reviewing = false; preview = null; description = ""
            }
        }) { Text("Share") } },
        dismissButton = { TextButton(onClick = { reviewing = false; preview = null; description = "" }) { Text("Cancel") } },
    )
}
