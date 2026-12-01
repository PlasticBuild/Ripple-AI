package com.plasticbuild.ripple.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.RippleBackup
import com.plasticbuild.ripple.ReusableSettingsProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BackupSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<Pair<String, Uri>?>(null) }
    fun transfer(uri: Uri, kind: String, importing: Boolean) {
        if (busy) return
        busy = true; status = null
        scope.launch {
            try { status = if (importing) RippleBackup.import(context, uri, kind) else RippleBackup.export(context, uri, kind) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: OutOfMemoryError) { status = "Not enough memory to finish the backup. Existing history is kept; retry after closing other work." }
            catch (failure: Exception) { status = failure.message ?: "The backup operation could not finish. Existing history is kept." }
            finally { busy = false }
        }
    }
    val exportHistory = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let { transfer(it, "history", false) } }
    val exportSettings = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let { transfer(it, "settings", false) } }
    val exportReusable = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && !busy) {
            busy = true; status = null
            scope.launch {
                try { status = ReusableSettingsProfile.export(context, uri) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { status = "Could not export the reusable settings profile. Existing settings are unchanged." }
                finally { busy = false }
            }
        }
    }
    val importHistory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { confirm = "history" to it } }
    val importSettings = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { confirm = "settings" to it } }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Backup and restore", style = MaterialTheme.typography.titleMedium)
            Text("Save a backup file or import one from a location you choose. Files contain private information and are not encrypted by Ripple.", style = MaterialTheme.typography.bodySmall)
            Text("Chat and snapshot history", style = MaterialTheme.typography.titleSmall)
            Text("Saved chats from all workspaces, attachments, snapshots, pins and snapshot analysis. Unsaved/Ghost chats, browser sign-ins and downloaded models are not included. History is merged without replacing existing items.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy, onClick = { exportHistory.launch("Ripple-history-${System.currentTimeMillis()}.zip") }, modifier = Modifier.fillMaxWidth().testTag("backup-export-history")) { Text("Export chat and snapshot history") }
            OutlinedButton(enabled = !busy, onClick = { importHistory.launch(arrayOf("application/zip", "application/octet-stream")) }, modifier = Modifier.fillMaxWidth().testTag("backup-import-history")) { Text("Import chat and snapshot history") }
            Text("Settings", style = MaterialTheme.typography.titleSmall)
            Text("Portable preferences and activation overlay configuration. Sign-ins, Android permissions, model files, selected folders and device-specific launcher choices are excluded. Matching preferences are replaced after confirmation.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy, onClick = { exportSettings.launch("Ripple-settings-${System.currentTimeMillis()}.zip") }, modifier = Modifier.fillMaxWidth().testTag("backup-export-settings")) { Text("Export settings") }
            OutlinedButton(enabled = !busy, onClick = { importSettings.launch(arrayOf("application/zip", "application/octet-stream")) }, modifier = Modifier.fillMaxWidth().testTag("backup-import-settings")) { Text("Import settings") }
            Text("Reusable settings profile", style = MaterialTheme.typography.titleSmall)
            Text("Export portable choices and supported effective defaults for review. Accounts, credentials, chats, workspaces and downloaded model state are excluded. Custom prompts can be private; review before publishing.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy, onClick = { exportReusable.launch("Ripple-reusable-settings-${System.currentTimeMillis()}.json") }, modifier = Modifier.fillMaxWidth().testTag("backup-export-reusable-settings")) { Text("Export reusable settings profile") }
            if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Working on your backup…") }
            status?.let { Text(it, modifier = Modifier.testTag("backup-status"), style = MaterialTheme.typography.bodySmall) }
        }
    }
    confirm?.let { (kind, uri) ->
        BlurredAlertDialog(onDismissRequest = { confirm = null }, title = { Text("Import ${if (kind == "history") "history" else "settings"}?") },
            text = { Text(if (kind == "history") "The file is checked before history is changed. Existing items stay; conflicting IDs stop the import. If storage becomes unavailable, some items may already be restored; retry safely. Imported items follow your retention settings. Imported chats are excluded from learning. Workspaces can be viewed under Storage."
                else "This replaces matching portable preferences and overlay configuration. Your chats and snapshots are kept. Sign-ins and Android permissions are not restored. Reopen Ripple afterward to apply every setting.") },
            confirmButton = { TextButton(onClick = { confirm = null; transfer(uri, kind, true) }) { Text("Import") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
}
