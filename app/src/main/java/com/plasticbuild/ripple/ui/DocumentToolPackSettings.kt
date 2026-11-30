package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.DocumentToolPack
import com.plasticbuild.ripple.DocumentToolPackImport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PackState(val installed: Boolean, val bundled: Boolean, val stored: Long, val expected: Long)

/** Optional public engine bytes only. The picker never selects documents to process or uploads files. */
@Composable
internal fun DocumentToolPackSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installed by remember { mutableStateOf(false) }
    var bundled by remember { mutableStateOf(false) }
    var stored by remember { mutableLongStateOf(0L) }
    var expected by remember { mutableLongStateOf(0L) }
    var progress by remember { mutableFloatStateOf(0f) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var control by remember { mutableStateOf<DocumentToolPackImport?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    LaunchedEffect(context, revision) {
        val state = withContext(Dispatchers.IO) {
            PackState(DocumentToolPack.installed(context), DocumentToolPack.bundled(context),
                DocumentToolPack.storedBytes(context), DocumentToolPack.expectedBytes(context))
        }
        installed = state.installed; bundled = state.bundled; stored = state.stored; expected = state.expected
    }
    DisposableEffect(Unit) { onDispose { control?.cancel(); operation?.cancel() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && operation == null) {
            val admitted = DocumentToolPackImport()
            control = admitted; progress = 0f; message = null
            val launched = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    DocumentToolPack.install(context, uri, admitted) { bytes, total -> progress = (bytes.toDouble() / total).toFloat() }
                    message = "Document tools installed. Processing stays on your device."
                } catch (canceled: CancellationException) { throw canceled }
                catch (_: Exception) { message = "The pack could not be installed. Choose the matching ZIP supplied with this build, check free storage, and close any document workspace." }
                finally { control = null; operation = null; revision++ }
            }
            operation = launched; launched.start()
        }
    }
    Column(Modifier.fillMaxWidth().testTag("document-tool-pack-settings"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Document tool pack", style = MaterialTheme.typography.titleMedium)
        Text(if (bundled) "Local PDF, Office, image, audio and video conversion engines are included with this build and set themselves up on first use. You can replace them with the matching ZIP supplied with Ripple. Nothing downloads automatically or uploads your documents."
            else "Optional local PDF, Office, image, audio and video conversion engines. Import the matching ZIP supplied with Ripple. Nothing downloads automatically or uploads your documents.", style = MaterialTheme.typography.bodySmall)
        Text(if (installed) "Installed · ${Formatter.formatFileSize(context, stored)} in private storage"
            else if (bundled) "Included with this build · ${Formatter.formatFileSize(context, expected)} · sets up on first use"
            else "Not installed · ${Formatter.formatFileSize(context, expected)} import", Modifier.testTag("document-pack-status"), style = MaterialTheme.typography.bodyMedium)
        Text("The ZIP stays compressed. Remove it to free its stored space; your chats, documents and speech models stay unchanged. Close all document tools before importing or removing.", style = MaterialTheme.typography.bodySmall)
        if (operation != null) {
            if (control != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { control?.cancel(); operation?.cancel(); message = "Stopping import. The installed pack is replaced only after verification finishes." }) { Text("Cancel import") }
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Removing document pack…", style = MaterialTheme.typography.bodySmall)
            }
        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                // File managers label ZIPs differently; the pack is still verified byte-for-byte before install.
                try { picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/x-zip", "application/octet-stream")) }
                catch (_: Exception) { message = "A system file picker is unavailable. Enable a document picker on this device, then choose the matching document tool pack ZIP." }
            }, modifier = Modifier.testTag("document-pack-import")) { Text(if (installed) "Replace pack…" else "Import pack…") }
            if (stored > 0L) TextButton(onClick = { confirmRemove = true }, modifier = Modifier.testTag("document-pack-remove")) { Text("Remove") }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (confirmRemove) AlertDialog(onDismissRequest = { confirmRemove = false },
        title = { Text("Remove document tools?") },
        text = { Text(if (bundled) "This removes only the stored engine copy. Local PDF and file conversion tools will set it up again from the copy included with this build."
            else "This removes only the optional engine ZIP. Local PDF and file conversion tools will ask you to import it again.") },
        confirmButton = { TextButton(onClick = {
            confirmRemove = false
            val launched = scope.launch(start = CoroutineStart.LAZY) {
                try { DocumentToolPack.remove(context); message = "Document tool pack removed." }
                catch (_: Exception) { message = "Close all document workspaces and wait for processing to finish, then try again." }
                finally { operation = null; revision++ }
            }
            operation = launched; launched.start()
        }) { Text("Remove pack") } }, dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Keep") } })
}
