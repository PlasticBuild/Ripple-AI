package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Choosing a tool only fills the draft. The user still attaches files and presses Send. */
@Composable
internal fun InlineDocumentToolPicker(text: Color, onChoose: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val catalog by produceState<List<AssistantPdfVisualTools.CatalogEntry>?>(null, context) {
        value = withContext(Dispatchers.IO) {
            runCatching { AssistantPdfVisualTools.allTools(context) }.getOrDefault(emptyList())
        }
    }
    Column(Modifier.fillMaxWidth().testTag("chat-document-tool-picker"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("chat-document-tool-picker-toggle")) {
            Text(if (expanded) "Hide document tools" else "Choose a document tool")
        }
        if (expanded) {
            Text("Choose a tool, attach its files, then send the instruction.",
                color = text.copy(alpha = .76f), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(query, { query = it }, singleLine = true,
                label = { Text("Find a document tool") },
                modifier = Modifier.fillMaxWidth().testTag("chat-document-tool-search"))
            when {
                catalog == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                catalog.isNullOrEmpty() -> Text("The bundled document tools could not be loaded.", color = text)
                else -> {
                    val matching = catalog.orEmpty().filter {
                        it.name.contains(query.trim(), ignoreCase = true) || it.id.contains(query.trim(), ignoreCase = true)
                    }
                    if (matching.isEmpty()) Text("No matching document tools.", color = text.copy(alpha = .76f))
                    else LazyColumn(Modifier.fillMaxWidth().height(240.dp)) {
                        items(matching, key = { it.id }) { entry ->
                            TextButton(onClick = {
                                onChoose("Use ${entry.name}")
                                expanded = false
                                query = ""
                            }, enabled = entry.unavailableReason == null,
                                modifier = Modifier.fillMaxWidth().testTag("chat-document-tool-${entry.id}")) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(entry.name, color = text, style = MaterialTheme.typography.bodyMedium)
                                    Text(entry.unavailableReason ?: if (entry.interactive) "Visual selections in chat" else "Run from your instruction",
                                        color = text.copy(alpha = .65f), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
