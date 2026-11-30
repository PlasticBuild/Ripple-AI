/* PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.SnapshotAnalysis
import com.plasticbuild.ripple.SnapshotAnalysisEngine
import com.plasticbuild.ripple.SnapshotAnalysisProgress

@Composable
internal fun SnapshotAnalysisSettings() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(SnapshotAnalysisEngine.enabled(context)) }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Analyze saved snapshots", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(enabled, { enabled = it; SnapshotAnalysisEngine.setEnabled(context, it) })
            }
            Text("While your phone is idle and charging, recognize text, translate it to English, and add a Local AI image description. Results stay with the snapshot on this device.")
            Text("Uses installed language packs and the optional on-device AI model. Nothing is uploaded or downloaded by this process. You can also open a snapshot and tap Analyze at any time.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun SnapshotAnalysisResults(id: String, analysis: SnapshotAnalysis?, progress: SnapshotAnalysisProgress, modifier: Modifier = Modifier) {
    Column(modifier.widthIn(max = 900.dp).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (progress.snapshotId == id && progress.running) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(progress.stage, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        if (progress.snapshotId == id) progress.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (analysis == null) Text(if (progress.snapshotId == id && progress.running) "Completed results will appear here and stay with this snapshot." else "Tap Analyze to recognize the text, translate it to English, and describe the image using the models on your phone.")
        else {
            AnalysisSection("Image description · Local AI", analysis.descriptionStatus) {
                analysis.description?.takeIf { it.isNotBlank() }?.let { SelectionContainer { Text(it) } }
            }
            AnalysisSection("Recognized text", analysis.ocrStatus) {
                if (analysis.blocks.isEmpty() && analysis.ocrStatus == "complete") Text("No text was found.")
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        analysis.blocks.forEach { block -> Text(block.text) }
                    }
                }
            }
            AnalysisSection("English translation", analysis.translationStatus) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        analysis.blocks.filter { !it.translatedText.isNullOrBlank() }.forEach { block ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(block.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(block.translatedText.orEmpty())
                            }
                        }
                    }
                }
                if (analysis.translationStatus == "complete" && analysis.blocks.none { !it.translatedText.isNullOrBlank() }) Text("No translation was needed.")
            }
            analysis.notes.distinct().forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text("Saved on this device. Deleting the snapshot also deletes this analysis. AI descriptions and translations may contain mistakes.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun AnalysisSection(title: String, status: String, content: @Composable ColumnScope.() -> Unit) {
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (status != "complete") Text(when (status) {
                "pending" -> "Not analyzed yet"
                "unavailable" -> "Some results are unavailable; see the details below."
                "failed" -> "Could not finish. Tap Analyze again to retry."
                else -> status
            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}
