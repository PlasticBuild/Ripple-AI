package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.ui.GlassPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WhisperModelSettingsButton() {
    var show by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { show = true }, modifier = Modifier.fillMaxWidth()) { Text("Speech recognition models") }
    if (show) WhisperModelSettingsDialog { show = false }
}

@Composable
internal fun WhisperModelSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val download by WhisperModelDownloads.status.collectAsStateWithLifecycle()
    val revision by WhisperModel.revision.collectAsStateWithLifecycle()
    var available by remember { mutableStateOf<List<WhisperModelAvailability>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var remove by remember { mutableStateOf<WhisperModelProfile?>(null) }
    val selected = remember(context, revision) { runCatching { WhisperModel.selection(context) }.getOrNull() }
    var languageMode by remember(context) { mutableStateOf(
        selected?.language?.let { WhisperLanguageMode.fromLanguage(it) } ?: WhisperLanguageMode.ENGLISH) }
    LaunchedEffect(context, revision, download.profileId, download.phase) {
        available = withContext(Dispatchers.IO) { WhisperModelDownloads.inventory(context) }
    }
    fun action(block: () -> Unit) {
        error = null
        try { block() } catch (failure: Exception) { error = failure.message ?: "The speech model setting could not be changed." }
    }
    fun dismiss() { onDismiss() }
    Dialog(onDismissRequest = ::dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.Center) {
            GlassPanel(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = maxHeight), radius = 28) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Speech recognition models", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = ::dismiss) { Icon(Icons.Default.Close, "Close speech models") }
                    }
                    Text("Small English (Whisper Tiny) is included and selected by default. Recognition stays on your phone; microphone audio is never uploaded. These models are separate from Local AI chat models.", style = MaterialTheme.typography.bodySmall)
                    Text("Optional models download only when you press Download and continue while Ripple is in the background. Use Pause here or in the download notification to stop. Larger models need more memory and processing time. Changes apply the next time listening starts.", style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth().testTag("speech-language-options"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WhisperLanguageMode.entries.forEach { mode ->
                            FilterChip(selected = languageMode == mode, onClick = { languageMode = mode },
                                label = { Text(mode.title) }, modifier = Modifier.weight(1f).testTag("speech-language-${mode.language}"))
                        }
                    }
                    Text("Choose a language option, then select a downloaded model below. Switching these options does not download or change the active model.", style = MaterialTheme.typography.bodySmall)
                    selected?.let { choice ->
                        val title = WhisperModelCatalog.familyForProfile(choice.profile.id)?.title ?: choice.profile.title
                        val language = WhisperLanguageMode.fromLanguage(choice.language)?.title.orEmpty()
                        Text("Active: $title · $language", Modifier.testTag("speech-active-model"), style = MaterialTheme.typography.labelLarge)
                    }
                    if (selected == null) Text("Your saved speech model choice is unavailable. Select an available model to reset it.", color = MaterialTheme.colorScheme.error)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (available.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (download.busy) {
                        val transferring = WhisperModelCatalog.profile(download.profileId.orEmpty())
                        Text(if (download.phase == WhisperDownloadPhase.REMOVING) "Removing speech model…"
                            else "${transferring?.title.orEmpty()} · ${if (download.phase == WhisperDownloadPhase.VERIFYING) "Verifying download…" else "Downloading · ${(download.progress * 100).toInt()}%"}",
                            style = MaterialTheme.typography.bodySmall)
                        if (download.phase == WhisperDownloadPhase.DOWNLOADING)
                            LinearProgressIndicator(progress = { download.progress }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (download.phase != WhisperDownloadPhase.REMOVING) Row {
                            TextButton(onClick = { WhisperModelDownloads.pause() }) { Text("Pause") }
                            TextButton(onClick = { action { download.profileId?.let { WhisperModelDownloads.remove(context, it) } } }) { Text("Cancel download") }
                        }
                    }
                    WhisperModelCatalog.families.forEach { family ->
                        val profile = family.profile(languageMode)
                        val item = available.firstOrNull { it.profile.id == profile.id } ?: return@forEach
                        val active = download.profileId == profile.id
                        val isSelected = selected?.profile?.id == profile.id && selected?.language == languageMode.language
                        Surface(modifier = Modifier.testTag("speech-family-${family.id}"), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .38f)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth().selectable(isSelected,
                                    enabled = item.ready && download.phase != WhisperDownloadPhase.REMOVING, role = Role.RadioButton,
                                    onClick = { action { WhisperModel.select(context, profile.id, languageMode.language) } }), verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(isSelected, onClick = null, enabled = item.ready)
                                    Column(Modifier.weight(1f)) {
                                        Text(family.title, style = MaterialTheme.typography.titleSmall)
                                        Text("${family.technicalName} · ${profile.parameters} · ${profile.sizeLabel} · ${profile.quantization}", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                Text(family.description, style = MaterialTheme.typography.bodySmall)
                                Text(if (languageMode == WhisperLanguageMode.ENGLISH) {
                                    if (profile.englishOnly) "English-only weights" else "Multilingual weights · English recognition"
                                } else "Automatic spoken-language detection", style = MaterialTheme.typography.bodySmall)
                                if (profile.bundled) Text("Included · no download needed", style = MaterialTheme.typography.labelMedium)
                                else if (item.ready) Text("Downloaded and verified", style = MaterialTheme.typography.labelMedium)
                                if (profile.minimumAvailableMemory > 0L) Text("Needs at least ${profile.minimumAvailableMemory / (1024L * 1024L)} MiB of available memory to start.", style = MaterialTheme.typography.bodySmall)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (!profile.bundled && !item.ready) {
                                        OutlinedButton(enabled = !download.busy, onClick = { action { WhisperModelDownloads.download(context, profile.id) } }) {
                                            Text(if (item.downloadedBytes > 0L) "Resume" else "Download")
                                        }
                                    }
                                    if (item.hasPrivateFiles) TextButton(enabled = !download.busy, onClick = { remove = profile }) {
                                        Text(if (profile.bundled) "Clear prepared copy" else "Delete")
                                    }
                                }
                                if (active) download.message?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                                    color = if (download.phase == WhisperDownloadPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
                            }
                        }
                    }
                }
            }
        }
    }
    remove?.let { profile ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text(if (profile.bundled) "Clear prepared speech model?" else "Delete ${profile.title}?") },
            text = { Text(if (profile.bundled) "Only the prepared private copy is removed. The included model stays in the app and can prepare again without a download."
                else "This removes the model and any unfinished download from private storage. If selected, recognition returns to Small English (Whisper Tiny).") },
            confirmButton = { TextButton(onClick = { action { WhisperModelDownloads.remove(context, profile.id) }; remove = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Keep") } })
    }
}
