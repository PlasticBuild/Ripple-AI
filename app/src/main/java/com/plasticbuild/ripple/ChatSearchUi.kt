package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/** Search uses visible text on this device; typing never invokes a chat provider. */
@Composable
internal fun ChatSearchField(query: String, onQuery: (String) -> Unit, busy: Boolean = false,
    placeholder: String = "Describe the chat you're looking for", modifier: Modifier = Modifier) {
    OutlinedTextField(value = query, onValueChange = { onQuery(it.take(512)) },
        modifier = modifier.fillMaxWidth().testTag("chat-search-query"), singleLine = true,
        label = { Text("Find chat") }, placeholder = { Text(placeholder) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        leadingIcon = { Icon(Icons.Default.Search, null) },
        trailingIcon = {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Close, "Clear search") }
        })
}

@Composable
internal fun ChatSearchResultCard(match: ChatSearch.ChatMatch, onJump: () -> Unit, onUseContext: () -> Unit,
    enabled: Boolean = true, modifier: Modifier = Modifier) {
    OutlinedCard(modifier.fillMaxWidth().testTag("chat-search-result:${match.summary.id}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(match.summary.title.ifBlank { "Conversation" }, style = MaterialTheme.typography.titleSmall)
            Text(match.snippet, style = MaterialTheme.typography.bodySmall, maxLines = 5)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onJump, enabled = enabled, modifier = Modifier.testTag("chat-search-jump:${match.summary.id}")) { Text("Jump to chat") }
                TextButton(onClick = onUseContext, enabled = enabled, modifier = Modifier.testTag("chat-search-context:${match.summary.id}")) { Text("Use as context") }
            }
        }
    }
}

@Composable
internal fun FindInChatDialog(messages: List<LumoMessage>, onJump: (String) -> Unit, onDismiss: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<ChatSearch.MessageMatch>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(messages, query) {
        matches = emptyList(); searching = false
        if (query.isBlank()) return@LaunchedEffect
        searching = true
        try {
            kotlinx.coroutines.delay(180)
            matches = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ChatSearch.inConversation(messages, query) }
        } finally { searching = false }
    }
    AlertDialog(onDismissRequest = onDismiss, modifier = Modifier.testTag("find-in-chat-dialog"),
        title = { Text("Find in chat") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(query, { query = it.take(512) }, singleLine = true,
                    label = { Text("What are you looking for?") },
                    placeholder = { Text("The part about our travel plans") },
                    modifier = Modifier.fillMaxWidth().testTag("find-in-chat-query"),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search))
                Text(if (query.isBlank()) "Describe a topic or phrase. Search stays on this device. You can use your keyboard's dictation."
                    else if (searching) "Searching messages…"
                    else if (matches.isEmpty()) "No matching messages. Try a name, phrase, or a few different words."
                    else "${matches.size} matching messages", style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(matches, key = { it.messageId }) { match ->
                        OutlinedCard(onClick = { onJump(match.messageId) }, modifier = Modifier.fillMaxWidth().testTag("find-message:${match.messageId}")) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(if (match.role == "user") "You" else "Assistant", style = MaterialTheme.typography.labelMedium)
                                Text(match.snippet, style = MaterialTheme.typography.bodySmall, maxLines = 5)
                                Text("Jump to message", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } })
}

internal data class ChatSearchRecommendation(val query: String, val matches: List<ChatSearch.ChatMatch>)
