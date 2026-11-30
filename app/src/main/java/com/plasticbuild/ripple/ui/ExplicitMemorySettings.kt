package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.plasticbuild.ripple.ChatProvider
import com.plasticbuild.ripple.UserMemoryStore
import com.plasticbuild.ripple.WorkspaceStore

/** Shows only direct user requests; opening this list never runs a learner. */
@Composable
internal fun ExplicitMemorySettings() {
    val workspace by WorkspaceStore.state.collectAsStateWithLifecycle()
    key(workspace.active) {
        val context = LocalContext.current
        val content = remember { WorkspaceStore.bound(context) }
        val memory by UserMemoryStore.state.collectAsStateWithLifecycle()
        val status by UserMemoryStore.status.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()
        var removing by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(content) { UserMemoryStore.refresh(content) }
        GlassPanel(Modifier.fillMaxWidth().testTag("explicit-memory-list")) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Explicit memory", style = MaterialTheme.typography.titleMedium)
                Text("Things you asked Ripple to remember in ${workspace.title}. Ghost chats and chats excluded from learning are not added.", style = MaterialTheme.typography.bodySmall)
                if (memory.explicitRequests.isEmpty()) {
                    Text("No saved requests. In chat, say “Remember that…” followed by the exact detail.", style = MaterialTheme.typography.bodyMedium)
                }
                memory.explicitRequests.forEach { item ->
                    key(item.id) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(item.text, style = MaterialTheme.typography.bodyMedium)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(ChatProvider.fromKey(item.provider).title, style = MaterialTheme.typography.labelSmall)
                                TextButton(enabled = removing == null, onClick = {
                                    removing = item.id
                                    scope.launch {
                                        try {
                                            if (WorkspaceStore.isSelected(content)) UserMemoryStore.removeExplicit(content, item.id)
                                            error = null
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (failure: Exception) { error = failure.message ?: "This memory couldn't be removed." }
                                        finally { removing = null }
                                    }
                                }) { Text("Forget") }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                (error ?: status)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
