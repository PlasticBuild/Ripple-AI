package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only explicit GenieX debug builds can manage this retired pack as an NPU qualification candidate. */
@Composable
internal fun GenieXTextModelSettings() {
    if (!GenieXAvailability.enabled) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profile = LocalModelCatalog.qwen35Q4Text
    val capability = remember { LocalNpuCapabilities.of(profile) }
    val supported = remember { GenieXRuntimePack.supportedDevice() }
    val available = LocalNpuCapabilities.genieXControlsAvailable(capability, GenieXAvailability.enabled, supported)
    val selection by LocalModelManager.selectionRevision.collectAsStateWithLifecycle()
    val installations by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    val status by LocalModelManager.status.collectAsStateWithLifecycle()
    val plan by LocalModelManager.downloadPlan.collectAsStateWithLifecycle()
    var installed by remember { mutableStateOf(false) }
    var onDisk by remember { mutableLongStateOf(0L) }
    var pendingStart by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var removePrompt by remember { mutableStateOf(false) }
    LaunchedEffect(context, installations, status.phase) {
        val result = withContext(Dispatchers.IO) {
            (LocalModelManager.installedModel(context, profile.id) != null) to
                runCatching { LocalModelManager.downloadedBytes(context, profile.id) }.getOrDefault(0L)
        }
        installed = result.first; onDisk = result.second
    }
    val selected = remember(context, selection) {
        !LocalModelManager.automatic(context) && LocalModelManager.selectedProfile(context).id == profile.id
    }
    val transfer = status.takeIf { it.profileId == profile.id }
    val working = pendingStart || transfer?.phase == LocalModelPhase.DOWNLOADING || transfer?.phase == LocalModelPhase.VERIFYING
    val queueBusy = plan.phase == LocalModelDownloadPhase.DOWNLOADING || plan.phase == LocalModelDownloadPhase.VERIFYING
    val format: (Long) -> String = { Formatter.formatShortFileSize(context, it) }
    Column(Modifier.fillMaxWidth().testTag("geniex-text-model-settings"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("GenieX qualification model", style = MaterialTheme.typography.titleSmall)
        Text("${profile.title} · ${format(profile.totalBytes)}", style = MaterialTheme.typography.bodyMedium)
        Text("This exact Q4_0 text artifact is the only GenieX model admitted by this build. " +
            "It remains retired from ordinary model choices. Downloading keeps your current model; selecting it keeps your compute and provider choices. " +
            "For NPU testing, turn Fusion off, then choose GenieX and Qualcomm NPU separately. Rust CPU remains available for comparison. " +
            "Photos and Fusion are unavailable. Phone qualification, operation placement, speed and answer quality are pending.",
            style = MaterialTheme.typography.bodySmall)
        Text(when {
            !available -> "Model controls require the exact pinned pack and a supported Snapdragon 8 Elite (SM8750) phone."
            installed && selected -> "Installed and selected. Compute and provider choices are unchanged."
            installed -> "Installed"
            else -> "Not installed"
        }, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("geniex-text-model-status"))
        if (!installed) Text(LiteRtNpuText.download(if (working) transfer?.downloadedBytes ?: onDisk else onDisk,
            profile.totalBytes, if (working) transfer?.phase else null, format), style = MaterialTheme.typography.labelMedium)
        if (working) {
            if (transfer == null || transfer.phase == LocalModelPhase.IDLE) {
                Text("Starting download…", modifier = Modifier.testTag("geniex-text-model-starting"))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else LinearProgressIndicator(progress = { transfer.progress }, modifier = Modifier.fillMaxWidth())
            TextButton(onClick = { LocalModelManager.cancel() }) { Text("Pause") }
            Text("The model download continues in the background and can be paused from its notification.", style = MaterialTheme.typography.bodySmall)
        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!installed) OutlinedButton(onClick = {
                message = null; pendingStart = true
                try {
                    val job = LocalModelManager.downloadPack(context, profile.id)
                    // Observe only: disposing this settings screen must not cancel the service-owned transfer.
                    scope.launch { try { job.join() } finally { pendingStart = false } }
                } catch (cancelled: CancellationException) { pendingStart = false; throw cancelled }
                catch (failure: Exception) { pendingStart = false; message = failure.message ?: "The model download could not start. Try again." }
            }, enabled = available && !queueBusy, modifier = Modifier.testTag("geniex-text-model-download")) {
                Text(if (onDisk > 0) "Resume download" else "Download model")
            }
            if (installed && !selected) OutlinedButton(onClick = { LocalModelManager.selectProfile(context, profile.id) },
                enabled = available && !queueBusy, modifier = Modifier.testTag("geniex-text-model-select")) { Text("Select model") }
            if (installed || onDisk > 0L || (transfer?.downloadedBytes ?: 0L) > 0L) TextButton(onClick = { removePrompt = true },
                modifier = Modifier.testTag("geniex-text-model-remove")) { Text("Remove") }
        }
        if (!installed && queueBusy) {
            Text(LocalModelManager.GENIEX_QUEUE_BUSY, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("geniex-text-model-download-blocked"))
            TextButton(onClick = { LocalModelManager.pauseAll() }) { Text("Pause other model downloads") }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        transfer?.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (removePrompt) AlertDialog(onDismissRequest = { removePrompt = false }, title = { Text("Remove ${profile.title}?") },
        text = { Text("Local AI stops before Ripple removes this pack. Other packs and saved conversations are kept.") },
        confirmButton = { TextButton(onClick = { removePrompt = false; LocalModelManager.delete(context, profile.id) }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { removePrompt = false }) { Text("Keep") } })
}
