package com.plasticbuild.ripple.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ChatHistoryStore
import com.plasticbuild.ripple.DeletedChat
import com.plasticbuild.ripple.data.RecentlyDeletedSettings
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

@Composable
internal fun ChatTrashDialog(context: Context, chats: List<DeletedChat>, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var permanent by remember { mutableStateOf<List<String>?>(null) }
    var retention by remember { mutableIntStateOf(RecentlyDeletedSettings.days(context)) }
    var retentionChoice by remember { mutableStateOf<Int?>(null) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "Chat recovery could not finish." }
            finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Recently deleted chats") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Restore keeps messages, draft, attachments, original dates and pin. Ghost chats are never saved here. Restoring creates a new chat so a stopped reply cannot change it.")
            Text("Keep deleted chats and snapshots", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RecentlyDeletedSettings.OPTIONS.forEach { days -> FilterChip(retention == days, { retentionChoice = days }, enabled = !busy,
                    label = { Text(if (days == 0) "Off" else "${days}d") }) }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (chats.isEmpty()) Text("No deleted chats in this workspace.")
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 300.dp)) { items(chats, key = { it.chat.id }) { deleted -> Column {
                HorizontalDivider()
                Text(deleted.chat.title, style = MaterialTheme.typography.titleSmall)
                Text("${deleted.chat.messageCount} messages · Deleted ${date.format(Date(deleted.deletedAt))}", style = MaterialTheme.typography.bodySmall)
                if (retention > 0) Text("Expires ${date.format(Date(deleted.deletedAt + retention * 86_400_000L))}", style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onClick = { run { ChatHistoryStore.restoreDeleted(context, listOf(deleted.chat.id)) } }, enabled = !busy) { Text("Restore") }
                    TextButton(onClick = { permanent = listOf(deleted.chat.id) }, enabled = !busy) { Text("Delete forever") }
                }
            } } }
        }
    }, confirmButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Done") } }, dismissButton = {
        if (chats.isNotEmpty()) TextButton(onClick = { permanent = chats.map { it.chat.id } }, enabled = !busy) { Text("Empty trash") }
    })
    permanent?.let { ids -> AlertDialog(onDismissRequest = { permanent = null }, title = { Text("Permanently delete ${ids.size} chats?") },
        text = { Text("Their messages, drafts and saved attachments will be removed. This cannot be undone.") },
        confirmButton = { TextButton(onClick = { permanent = null; run { ChatHistoryStore.deletePermanently(context, ids) } }) { Text("Delete forever") } },
        dismissButton = { TextButton(onClick = { permanent = null }) { Text("Cancel") } }) }
    retentionChoice?.let { days -> AlertDialog(onDismissRequest = { retentionChoice = null }, title = { Text("Change deletion retention?") },
        text = { Text(if (days == 0) "Turn off deleted chat and snapshot recovery. Existing trash will be permanently cleared during cleanup."
            else "Keep deleted chats and snapshots for $days days. Older items will be permanently removed during cleanup.") },
        confirmButton = { TextButton(onClick = { retentionChoice = null; run {
            withContext(Dispatchers.IO) { RecentlyDeletedSettings.setDays(context, days) }; retention = days
            ChatHistoryStore.cleanupRecentlyDeleted(context); ChatHistoryStore.refresh(context); SnapshotStore.refresh(context).join()
        } }) { Text("Apply") } }, dismissButton = { TextButton(onClick = { retentionChoice = null }) { Text("Cancel") } }) }
}
