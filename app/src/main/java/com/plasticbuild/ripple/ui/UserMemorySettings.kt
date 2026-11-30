package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.plasticbuild.ripple.WorkspaceStore
import com.plasticbuild.ripple.UserMemoryStore
import com.plasticbuild.ripple.ChatProvider
import com.plasticbuild.ripple.ProviderRegistry
import com.plasticbuild.ripple.ExternalActivityGuard
import com.plasticbuild.ripple.RetentionChoices
import java.io.IOException

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun UserMemorySettings() {
    val workspace by WorkspaceStore.state.collectAsStateWithLifecycle()
    key(workspace.active) { UserMemorySettingsContent(workspace.title) }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun UserMemorySettingsContent(workspaceTitle: String) {
    val context = LocalContext.current
    val content = remember { WorkspaceStore.bound(context) }
    val scope = rememberCoroutineScope()
    val memory by UserMemoryStore.state.collectAsStateWithLifecycle()
    var bank by rememberSaveable { mutableStateOf("local") }
    val provider = ChatProvider.fromKey(bank)
    val document = memory.documents[if (memory.unified) "shared" else bank].orEmpty()
    val status by UserMemoryStore.status.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(UserMemoryStore.enabled(content)) }
    var proposedUnified by remember { mutableStateOf<Boolean?>(null) }
    var proposedRetention by remember { mutableStateOf<Pair<ChatProvider, Int>?>(null) }
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    val documentBanks = (records.map { it.id } + memory.documents.filter { it.key != "shared" && it.value.isNotBlank() }.keys).distinct()
    fun bankTitle(id: String) = records.firstOrNull { it.id == id }?.title ?: "Removed assistant (${id.takeLast(6)})"
    val retention = remember { mutableStateMapOf<String, Int>() }
    val retentionSaving = remember { mutableStateMapOf<String, Boolean>() }
    var editing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var pendingImport by remember { mutableStateOf<String?>(null) }
    var clear by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var importGuard by rememberSaveable { mutableStateOf<String?>(null) }
    var exportGuard by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { UserMemoryStore.refresh(content) }
    fun changeRetention(target: ChatProvider, days: Int) {
        if (days == RetentionChoices.OFF) {
            UserMemoryStore.setRetentionEnabled(content, target, false)
            retentionSaving[target.key] = false
        } else scope.launch {
            try {
                UserMemoryStore.setRetentionDays(content, target, days)
                UserMemoryStore.setRetentionEnabled(content, target, true)
                retention[target.key] = days; retentionSaving[target.key] = true
                proposedRetention = null; error = null
            } catch (failure: Exception) { error = failure.message ?: "Retention couldn't be changed." }
        }
    }
    fun save(text: String) {
        busy = true
        scope.launch {
            try { UserMemoryStore.save(content, text, provider); editing = false; pendingImport = null; clear = false; error = null }
            catch (failure: Exception) { error = failure.message ?: "Memory couldn't be saved." }
            finally { busy = false }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        ExternalActivityGuard.finish(context, exportGuard); exportGuard = null
        if (uri != null && WorkspaceStore.isSelected(content)) scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(document.toByteArray(Charsets.UTF_8)) } ?: throw IOException("The chosen file couldn't be opened.") }
                error = null
            } catch (failure: Exception) { error = failure.message ?: "Memory couldn't be exported." }
            finally { busy = false }
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        ExternalActivityGuard.finish(context, importGuard); importGuard = null
        if (uri != null && WorkspaceStore.isSelected(content)) scope.launch {
            busy = true
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (true) {
                            val count = input.read(buffer); if (count < 0) break
                            if (output.size() + count > UserMemoryStore.MAX_DOCUMENT_BYTES) throw IOException("Choose a memory document under 16 KB.")
                            output.write(buffer, 0, count)
                        }
                        output.toString("UTF-8")
                    } ?: throw IOException("The chosen file couldn't be read.")
                }
                pendingImport = text; error = null
            } catch (failure: Exception) { error = failure.message ?: "Memory couldn't be imported." }
            finally { busy = false }
        }
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Shared memory", style = MaterialTheme.typography.titleMedium); Text(if (WorkspaceStore.id(content) == com.plasticbuild.ripple.WorkspaceId.DEFAULT) "Your preferences, across assistants" else "${workspaceTitle} · across assistants in this workspace", style = MaterialTheme.typography.bodySmall) }
                Switch(enabled, { enabled = it; UserMemoryStore.setEnabled(content, it) })
            }
            Text("Choose which chats can teach memory and which assistants can read it. Sharing and learning are independent. Nothing is sent merely by opening or editing these notes.")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("One shared document"); Text(if (memory.unified) "Enabled assistants can use the same notes" else "Each assistant has its own notes", style = MaterialTheme.typography.bodySmall) }
                Switch(memory.unified, { proposedUnified = it }, enabled = !busy && !editing)
            }
            Text("Learning uses the downloaded local AI while charging on Wi-Fi, including saved online chats. Automatic notes quote statements you made about yourself; review them for mistakes. Retention applies to notes learned from each source. Notes you write or import stay until you remove them.", style = MaterialTheme.typography.bodySmall)
            records.forEach { record -> key(record.id) {
                val target = record.provider
                HorizontalDivider()
                val days = retention[target.key] ?: UserMemoryStore.retentionDays(content, target)
                MemoryProviderControls(target, enabled, days, retentionSaving[target.key] ?: UserMemoryStore.retentionEnabled(content, target)) { selected ->
                    if (RetentionChoices.shorter(days, selected)) proposedRetention = target to selected else changeRetention(target, selected)
                }
            } }
            if (!memory.unified) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                documentBanks.forEach { id -> FilterChip(bank == id, { bank = id; editing = false }, label = { Text(bankTitle(id)) }, enabled = !busy && !editing) }
            }
            Text(if (memory.unified) "Shared document" else "${bankTitle(bank)} document", style = MaterialTheme.typography.titleSmall)
            if (editing) {
                OutlinedTextField(draft, { if (it.toByteArray(Charsets.UTF_8).size <= UserMemoryStore.MAX_DOCUMENT_BYTES) draft = it }, Modifier.fillMaxWidth(), label = { Text("About me and things to remember") }, minLines = 6, maxLines = 14)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(onClick = { save(draft) }, enabled = !busy) { Text("Save memory") }
                    TextButton(onClick = { editing = false }, enabled = !busy) { Text("Cancel") }
                }
            } else {
                Text(document.ifBlank { "No memory saved yet." }, style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { draft = document; editing = true }, enabled = !busy) { Text("Edit memory") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = {
                    try { error = null; importGuard = ExternalActivityGuard.begin(context); import.launch(arrayOf("text/plain", "text/markdown", "application/octet-stream")) }
                    catch (failure: Exception) { ExternalActivityGuard.finish(context, importGuard); importGuard = null; error = failure.message ?: "The file picker couldn't be opened." }
                }, enabled = !busy) { Text("Import") }
                TextButton(onClick = {
                    try { error = null; exportGuard = ExternalActivityGuard.begin(context); export.launch("Ripple-Memory.md") }
                    catch (failure: Exception) { ExternalActivityGuard.finish(context, exportGuard); exportGuard = null; error = failure.message ?: "The file picker couldn't be opened." }
                }, enabled = !busy && document.isNotBlank()) { Text("Export") }
                TextButton(onClick = { clear = true }, enabled = !busy && document.isNotBlank()) { Text("Clear") }
            }
            (error ?: status)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
    if (pendingImport != null) AlertDialog(onDismissRequest = { pendingImport = null }, title = { Text("Replace your memory document?") }, text = { Text("This replaces the current notes. You can export them first. Imported notes will accompany future chats when shared memory is enabled.") }, confirmButton = { TextButton(onClick = { save(pendingImport!!) }, enabled = !busy) { Text("Replace") } }, dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("Cancel") } })
    if (clear) AlertDialog(onDismissRequest = { clear = false }, title = { Text("Clear shared memory?") }, text = { Text("These notes will be removed. Previously processed messages won't be learned again, but new chats can add new memories while learning is on.") }, confirmButton = { TextButton(onClick = { save("") }, enabled = !busy) { Text("Clear memory") } }, dismissButton = { TextButton(onClick = { clear = false }) { Text("Keep") } })
    proposedUnified?.let { unified -> AlertDialog(onDismissRequest = { proposedUnified = null }, title = { Text(if (unified) "Combine memory documents?" else "Separate memory documents?") }, text = { Text(if (unified) "This combines the saved notes. Each assistant with sharing enabled can receive the combined memory on your next message." else "Learned notes move to the assistant they came from. Notes you wrote or imported are copied to the documents of all connected assistants; you can then edit each separately.") }, confirmButton = { TextButton(onClick = {
        busy = true
        scope.launch { try { UserMemoryStore.setUnified(content, unified); proposedUnified = null; error = null } catch (failure: Exception) { error = failure.message } finally { busy = false } }
    }, enabled = !busy) { Text(if (unified) "Combine" else "Separate") } }, dismissButton = { TextButton(onClick = { proposedUnified = null }) { Text("Cancel") } }) }
    proposedRetention?.let { (target, days) -> AlertDialog(onDismissRequest = { proposedRetention = null }, title = { Text("Change ${target.title} memory retention?") }, text = { Text("Notes learned from these chats expire after $days days. Older notes will be deleted now, including in the shared document. Your manually written notes are kept.") }, confirmButton = { TextButton(onClick = { changeRetention(target, days) }) { Text("Apply") } }, dismissButton = { TextButton(onClick = { proposedRetention = null }) { Text("Cancel") } }) }
}

@Composable
private fun MemoryProviderControls(provider: ChatProvider, enabled: Boolean, days: Int, saving: Boolean, changeDays: (Int) -> Unit) {
    val context = LocalContext.current
    val content = remember { WorkspaceStore.bound(context) }
    var learns by remember { mutableStateOf(UserMemoryStore.learningPreference(content, provider)) }
    var shares by remember { mutableStateOf(UserMemoryStore.sharesWith(content, provider)) }
    Text(provider.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    Row(verticalAlignment = Alignment.CenterVertically) { Text("Learn from these chats", Modifier.weight(1f)); Switch(learns, { learns = it; UserMemoryStore.setLearning(content, provider, it) }, enabled = enabled && saving) }
    Row(verticalAlignment = Alignment.CenterVertically) { Text("Share memory with this AI", Modifier.weight(1f)); Switch(shares, { shares = it; UserMemoryStore.setSharing(content, provider, it) }, enabled = enabled) }
    Text(if (!provider.isLocal) "When sharing is on, relevant memory is sent to ${provider.title} with your next message." else "Shared memory stays on the device for local AI requests.", style = MaterialTheme.typography.bodySmall)
    RetentionSlider("Memory retention", days, saving, select = changeDays)
}
