package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.GlassPanel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Optional local containers. Names are labels; immutable UUIDs own all content. */
@Composable
fun WorkspacesSettingsControls() = WorkspaceControls(settings = true)

/** Lives outside the pager's swipe strip and is entirely absent while disabled. */
@Composable
fun WorkspacePickerControls() = WorkspaceControls(settings = false)

@Composable
private fun WorkspaceControls(settings: Boolean) {
    val context = LocalContext.current
    val state by WorkspaceStore.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var manage by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<WorkspaceRecord?>(null) }
    var deleting by remember { mutableStateOf<WorkspaceRecord?>(null) }
    var name by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { WorkspaceStore.refresh(context) }
    fun perform(action: suspend () -> Unit) {
        if (busy || LumoSupport.workspaceChanging) return
        busy = true; error = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "The workspace couldn't be changed." }
            finally { WorkspaceStore.refresh(context); busy = false }
        }
    }
    val available = !busy && !LumoSupport.workspaceChanging
    if (settings) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Workspaces", style = MaterialTheme.typography.titleMedium)
                    Text("Separate chats and memory for different activities", style = MaterialTheme.typography.bodySmall)
                }
                Switch(state.enabled, { enable -> perform {
                    val remembered = state.selected.takeIf { id -> state.records.any { it.id == id && !it.deleting } } ?: WorkspaceId.DEFAULT
                    LumoSupport.changeWorkspace(context, WorkspaceSelection(enable, remembered))
                } }, enabled = available, modifier = Modifier.testTag("workspaces-enabled"))
            }
            Text("Off uses Default. Enabling starts with your existing Default data; new workspaces start empty. Disabling preserves every workspace.", style = MaterialTheme.typography.bodySmall)
            Text("Snapshots are a shared library. Named workspaces use a snapshot only when you attach it explicitly. Connections, models and app preferences are shared.", style = MaterialTheme.typography.bodySmall)
            TextButton({ manage = true }, enabled = available) { Text("Manage workspaces") }
            if (state.enabled) Text("Current workspace: ${state.title}", style = MaterialTheme.typography.labelLarge)
        }
    } else if (state.enabled) {
        Box(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(start = 22.dp, end = 22.dp, bottom = 8.dp)) {
            GlassPanel(Modifier.fillMaxWidth(), radius = 20) {
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("workspace-picker")
                    .clickable(enabled = available, role = Role.Button) { menu = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Default.FolderOpen, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("Workspace: ${state.title}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(if (menu) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(22.dp))
                }
            }
            DropdownMenu(menu, { menu = false }) {
                state.records.filterNot { it.deleting }.forEach { record ->
                    DropdownMenuItem(text = { Text(record.name + if (record.id == state.active) " · current" else "") },
                        onClick = { menu = false; perform { LumoSupport.changeWorkspace(context, WorkspaceSelection(true, record.id)) } })
                }
                DropdownMenuItem(text = { Text("Manage workspaces") }, onClick = { menu = false; manage = true })
            }
        }
    }
    if (manage) AlertDialog(onDismissRequest = { if (available) manage = false },
        title = { Text("Workspaces") },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Each workspace owns its history, saved attachments and memory. Nothing is copied or merged when switching.")
            state.records.forEach { record ->
                Column(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { perform {
                        LumoSupport.changeWorkspace(context, WorkspaceSelection(true, record.id)); manage = false
                    } }, enabled = available && !record.deleting, modifier = Modifier.testTag("workspace-select-${record.id.value}")) {
                        Text(record.name + when { record.deleting -> " · cleanup incomplete"; record.id == state.active -> " · current"; else -> "" })
                    }
                    if (record.id != WorkspaceId.DEFAULT) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton({ name = record.name; renaming = record }, enabled = available && !record.deleting,
                            modifier = Modifier.weight(1f).semantics { contentDescription = "Rename ${record.name}" }) {
                            Text("Rename")
                        }
                        TextButton({ deleting = record }, enabled = available,
                            modifier = Modifier.weight(1f).semantics { contentDescription = "Delete ${record.name}" }) {
                            Text("Delete")
                        }
                    }
                }
            }
            TextButton({ name = ""; creating = true }, enabled = available && state.records.size <= 20) { Text("Create workspace") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton({ manage = false }, enabled = available) { Text("Done") } })
    if (creating || renaming != null) AlertDialog(onDismissRequest = { if (available) { creating = false; renaming = null } },
        title = { Text(if (creating) "Create workspace" else "Rename workspace") },
        text = { Column {
            OutlinedTextField(name, { if (it.length <= 40) name = it }, label = { Text("Workspace name") }, singleLine = true,
                modifier = Modifier.testTag("workspace-name"))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton({
            val editing = renaming
            perform {
                if (editing == null) {
                    val id = WorkspaceStore.create(context, name)
                    creating = false
                    LumoSupport.changeWorkspace(context, WorkspaceSelection(true, id))
                    manage = false
                } else { WorkspaceStore.rename(context, editing.id, name); renaming = null }
            }
        }, enabled = available && name.isNotBlank()) { Text(if (creating) "Create" else "Save name") } },
        dismissButton = { TextButton({ creating = false; renaming = null }, enabled = available) { Text("Cancel") } })
    deleting?.let { record -> AlertDialog(onDismissRequest = { if (available) deleting = null },
        title = { Text("Delete ${record.name}?") },
        text = { Text("Delete this workspace's chats, saved attachments, summaries and memory from Ripple. This cannot be undone. Default and the shared snapshot library are kept.") },
        confirmButton = { TextButton({ perform { LumoSupport.deleteWorkspace(context, record.id); deleting = null } }, enabled = available) { Text("Delete workspace") } },
        dismissButton = { TextButton({ deleting = null }, enabled = available) { Text("Cancel") } }) }
    if (!manage && error != null) AlertDialog(onDismissRequest = { error = null }, title = { Text("Workspace unchanged") },
        text = { Text(error.orEmpty()) }, confirmButton = { TextButton({ error = null }) { Text("OK") } })
}
