package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.data.RecentlyDeletedSettings
import com.plasticbuild.ripple.data.Snapshot
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

@Composable
internal fun SnapshotCollectionDialog(names: List<String>, count: Int, busy: Boolean,
    onDismiss: () -> Unit, onApply: (String?) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Collection · $count selected") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Keep related captures together. Originals and saved analysis stay with each capture.")
            OutlinedTextField(name, { name = it.take(48).filterNot(Char::isISOControl) }, label = { Text("New collection name") }, singleLine = true)
            names.forEach { existing -> TextButton(onClick = { onApply(existing) }, enabled = !busy) { Text(existing) } }
            TextButton(onClick = { onApply(null) }, enabled = !busy) { Text("Remove from collection") }
        }
    }, confirmButton = { TextButton(onClick = { onApply(name.trim()) }, enabled = name.isNotBlank() && !busy) { Text("Save collection") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } })
}

@Composable
internal fun SnapshotQuestionDialog(snapshots: List<Snapshot>, busy: Boolean, error: String?,
    onDismiss: () -> Unit, onPrepare: (String) -> Unit) {
    var question by rememberSaveable { mutableStateOf("Compare these captures. Cite the capture number for each finding.") }
    val formatter = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Ask about ${snapshots.size} captures") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Only these selected captures will be attached, in the order below. Review the draft in chat before sending.")
            snapshots.forEachIndexed { index, snapshot -> Text("Capture ${index + 1} · ${formatter.format(Date(snapshot.capturedAt))}", style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(question, { question = it.take(4000) }, label = { Text("Question") }, minLines = 3, maxLines = 7)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }, confirmButton = { TextButton(onClick = { onPrepare(question.trim()) }, enabled = !busy && question.isNotBlank() && snapshots.size in 1..6) { Text("Prepare in chat") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } })
}

@Composable
internal fun SnapshotTrashDialog(snapshots: List<Snapshot>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var permanent by remember { mutableStateOf<List<String>?>(null) }
    var retention by remember { mutableIntStateOf(RecentlyDeletedSettings.days(context)) }
    var pendingRetention by remember { mutableStateOf<Int?>(null) }
    val formatter = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "This action could not finish." }
            finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Recently deleted snapshots") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Restore keeps the original image, analysis, pin and collection. Restored captures receive a fresh history retention period. Ghost captures are never added here.")
            Text("Keep deleted chats and snapshots", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RecentlyDeletedSettings.OPTIONS.forEach { days -> FilterChip(selected = retention == days, onClick = { pendingRetention = days }, enabled = !busy,
                    label = { Text(if (days == 0) "Off" else "${days}d") }) }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (snapshots.isEmpty()) Text("No deleted snapshots.")
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 300.dp)) { items(snapshots, key = { it.id }) { snapshot -> Column {
                HorizontalDivider()
                Text(formatter.format(Date(snapshot.capturedAt)), style = MaterialTheme.typography.titleSmall)
                snapshot.collectionName?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text("${snapshot.width} × ${snapshot.height} · Deleted ${formatter.format(Date(snapshot.deletedAt ?: 0))}", style = MaterialTheme.typography.bodySmall)
                if (retention > 0) Text("Expires ${formatter.format(Date((snapshot.deletedAt ?: 0) + retention * 86_400_000L))}", style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onClick = { run { SnapshotStore.restore(context, listOf(snapshot.id)) } }, enabled = !busy) { Text("Restore") }
                    TextButton(onClick = { permanent = listOf(snapshot.id) }, enabled = !busy) { Text("Delete forever") }
                }
            } } }
        }
    }, confirmButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Done") } }, dismissButton = {
        if (snapshots.isNotEmpty()) TextButton(onClick = { permanent = snapshots.map { it.id } }, enabled = !busy) { Text("Empty trash") }
    })
    permanent?.let { ids -> AlertDialog(onDismissRequest = { permanent = null }, title = { Text("Permanently delete ${ids.size} snapshots?") },
        text = { Text("Their images and saved analysis will be removed. This cannot be undone.") },
        confirmButton = { TextButton(onClick = { permanent = null; run { SnapshotStore.deletePermanently(context, ids) } }) { Text("Delete forever") } },
        dismissButton = { TextButton(onClick = { permanent = null }) { Text("Cancel") } }) }
    pendingRetention?.let { days -> AlertDialog(onDismissRequest = { pendingRetention = null }, title = { Text("Change deletion retention?") },
        text = { Text(if (days == 0) "Turn off recovery for deleted chats and snapshots and permanently clear expired items, including all current trash. This cannot be undone."
            else "Keep deleted chats and snapshots for $days days. Items older than this are permanently removed during cleanup.") },
        confirmButton = { TextButton(onClick = { pendingRetention = null; run {
            withContext(Dispatchers.IO) { RecentlyDeletedSettings.setDays(context, days) }
            retention = days; SnapshotStore.refresh(context).join(); com.plasticbuild.ripple.ChatHistoryStore.cleanupRecentlyDeleted(context)
        } }) { Text("Apply") } }, dismissButton = { TextButton(onClick = { pendingRetention = null }) { Text("Cancel") } }) }
}
