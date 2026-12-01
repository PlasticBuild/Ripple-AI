package com.plasticbuild.ripple.ui

import android.content.Intent
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.LocalAiRamPreparation

@Composable
internal fun LocalAiRamSettings() {
    val context = LocalContext.current
    val revision by LocalAiRamPreparation.revision.collectAsStateWithLifecycle()
    val enabled = remember(context, revision) { LocalAiRamPreparation.enabled(context) }
    val observation by LocalAiRamPreparation.observation.collectAsStateWithLifecycle()
    GlassPanel(Modifier.fillMaxWidth().testTag("local-ai-ram-preparation")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Prepare RAM before Local AI loads", style = MaterialTheme.typography.titleMedium)
                    Text("Release Ripple's idle model before loading a different one. Off by default; switching may take longer. Active replies, the current screen, chats and downloads are kept. Other apps are not stopped.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(enabled, onCheckedChange = { LocalAiRamPreparation.setEnabled(context, it) })
            }
            if (enabled) observation?.let { sample ->
                fun label(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "unavailable"
                Text("Last whole-device available RAM: ${label(sample.beforeBytes)} → ${label(sample.afterBytes)}. Other apps also affect these readings.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("For device-wide cleanup on Samsung: Settings → Device care → Memory → Clean now.",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }.onFailure {
                    Toast.makeText(context, "Open your phone's Settings to manage device memory.", Toast.LENGTH_SHORT).show()
                }
            }) { Text("Open device settings") }
        }
    }
}
