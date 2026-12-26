package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Ephemeral assistant-owned output; it is never restored or appended to provider context. */
internal data class AssistantTranslationPresentation(val status: String,
    val result: AssistantTranslationEngine.Result? = null)

@Composable
internal fun AssistantTranslationCard(state: AssistantTranslationPresentation, onCancel: () -> Unit,
    onDismiss: () -> Unit, onCopy: (String) -> Unit, onRead: (String) -> Unit, onSettings: () -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).testTag("assistant-translation"),
        shape = MaterialTheme.shapes.medium, tonalElevation = 2.dp) {
        Column(Modifier.padding(12.dp)) {
            Text("On-device translation", style = MaterialTheme.typography.titleSmall)
            when (val result = state.result) {
                null -> {
                    Text(state.status, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onCancel) { Text("Cancel") }
                }
                is AssistantTranslationEngine.Result.Success -> {
                    Text(if (result.verbatim) "Original text · no translation needed"
                         else "${AssistantTranslationRequest.languageName(result.source)} → ${AssistantTranslationRequest.languageName(result.target)}",
                        style = MaterialTheme.typography.labelSmall)
                    SelectionContainer { Text(result.text, Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState())) }
                    Row {
                        TextButton(onClick = { onCopy(result.text) }) { Text("Copy") }
                        TextButton(onClick = { onRead(result.text) }) { Text("Read aloud") }
                        TextButton(onClick = onDismiss) { Text("Dismiss") }
                    }
                }
                is AssistantTranslationEngine.Result.Unavailable -> {
                    Text(result.message, style = MaterialTheme.typography.bodySmall)
                    Row {
                        if (result.missingPacks) TextButton(onClick = onSettings) { Text("Open Settings") }
                        TextButton(onClick = onDismiss) { Text("Dismiss") }
                    }
                }
            }
        }
    }
}
