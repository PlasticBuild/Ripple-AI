package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.LocalModelProfile
import com.plasticbuild.ripple.LocalModelDownloadPhase
import com.plasticbuild.ripple.LocalModelDownloadPlan
import com.plasticbuild.ripple.LocalModelManager

/** Presentation only: opening, dismissing or continuing never starts a download. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun FusionDownloadDialog(
    missingProfiles: List<LocalModelProfile>, hasInstalledModels: Boolean,
    onDownload: () -> Unit, onContinue: () -> Unit, onDismiss: () -> Unit,
    forFusion: Boolean = true,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var chosen by remember { mutableStateOf(false) }
    fun act(callback: () -> Unit) { if (!chosen) { chosen = true; callback() } }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            val shape = RoundedCornerShape(22.dp)
            // The opaque surface prevents text in the screen behind the dialog
            // from competing with its model names and download consent.
            Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = maxHeight.coerceAtMost(640.dp)),
                shape = shape, color = colors.surface, contentColor = colors.onSurface) {
                Column(Modifier.background(Brush.linearGradient(listOf(colors.primaryContainer.copy(alpha = .20f), colors.surface)))
                    .border(1.dp, colors.outlineVariant, shape).verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (forFusion) "Set up Fusion" else "Standard model downloads", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, if (forFusion) "Close Fusion setup" else "Close model downloads") }
                    }
                    Text(if (forFusion) "Fusion chooses one installed chat-and-photo model per request and needs at least two of them: Fast, Balanced, Quality, High Quality or Max Quality. Text-only and Qualcomm NPU packs cannot take part because they cannot answer photo requests. Download the missing standard packs, add an optional pack in model settings, or keep single model mode."
                        else "Download the missing Fast, Balanced and Quality packs for offline chat and photos. High Quality and Max Quality download individually in model settings. Your assistant, selected model and Fusion preference stay the same.")
                    missingProfiles.forEach { profile ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${profile.title} · ${profile.megabytes} MB", style = MaterialTheme.typography.titleSmall)
                            Text(profile.modelName, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (missingProfiles.isNotEmpty()) {
                        Text("Missing packs: ${Formatter.formatShortFileSize(context, missingProfiles.sumOf { it.totalBytes })}", style = MaterialTheme.typography.labelLarge)
                        Text("Downloads run one at a time using your current connection. Existing models are kept, and partial downloads can resume. You can pause or retry in Assistant & chat settings.", style = MaterialTheme.typography.bodySmall)
                    } else Text("All standard model packs are installed.", style = MaterialTheme.typography.bodyMedium)
                    if (!hasInstalledModels) Text(if (forFusion) "Fusion cannot answer until at least two chat-and-photo packs are installed."
                        else "Local AI can answer after a model has finished downloading.", style = MaterialTheme.typography.bodySmall)
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = !chosen, onClick = { act(onContinue) }) { Text(if (forFusion && missingProfiles.isNotEmpty()) "Keep single model mode" else if (hasInstalledModels) "Use installed" else "Later") }
                        if (missingProfiles.isNotEmpty()) Button(enabled = !chosen, onClick = { act(onDownload) }) { Text("Download standard models") }
                    }
                }
            }
        }
    }
}

/** Shared queue presentation. Only explicit callbacks can start or resume downloads. */
@Composable
internal fun LocalModelDownloads(
    plan: LocalModelDownloadPlan, allInstalled: Boolean,
    onDownloadAll: () -> Unit, onPause: () -> Unit, onResume: () -> Unit,
) {
    val active = plan.phase == LocalModelDownloadPhase.DOWNLOADING || plan.phase == LocalModelDownloadPhase.VERIFYING
    val resumable = plan.phase == LocalModelDownloadPhase.PAUSED || plan.phase == LocalModelDownloadPhase.ERROR
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!resumable) OutlinedButton(enabled = !active && !allInstalled, onClick = onDownloadAll) {
            Text(if (allInstalled) "Standard models installed" else "Download standard models")
        }
        if (plan.phase != LocalModelDownloadPhase.IDLE) {
            val pack = LocalModelManager.profiles.firstOrNull { it.id == plan.currentProfileId }
            Text(when (plan.phase) {
                LocalModelDownloadPhase.DOWNLOADING -> "Downloading ${pack?.title ?: "models"} · ${plan.completed}/${plan.total} ready"
                LocalModelDownloadPhase.VERIFYING -> "Verifying ${pack?.title ?: "models"} · ${plan.completed}/${plan.total} ready"
                LocalModelDownloadPhase.COMPLETE -> "All ${plan.total} model packs are ready"
                LocalModelDownloadPhase.ERROR -> "Download needs attention · ${plan.completed}/${plan.total} ready"
                else -> "Download paused · ${plan.completed}/${plan.total} ready"
            }, style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { plan.progress }, modifier = Modifier.fillMaxWidth())
            Text("${plan.downloadedBytes / 1_000_000} / ${(plan.totalBytes + 999_999) / 1_000_000} MB", style = MaterialTheme.typography.labelMedium)
            plan.message?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = if (plan.phase == LocalModelDownloadPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
            if (active) OutlinedButton(onClick = onPause) { Text("Pause downloads") }
            if (resumable) OutlinedButton(onClick = onResume) {
                Text(if (plan.phase == LocalModelDownloadPhase.ERROR) "Retry downloads" else "Resume downloads")
            }
        }
    }
}
