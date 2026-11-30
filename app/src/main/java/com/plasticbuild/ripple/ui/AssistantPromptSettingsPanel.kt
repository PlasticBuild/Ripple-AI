package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.plasticbuild.ripple.AssistantPromptContext
import com.plasticbuild.ripple.AssistantPromptView

/** Uniform entry cards; the existing editors retain their own saved instruction layers. */
@Composable
internal fun AssistantPromptSettingsPanel(visibleSections: Set<String>? = null, anchor: (String) -> Modifier = { Modifier }) {
    var editorKey by rememberSaveable { mutableStateOf<String?>(null) }
    var braveEditor by rememberSaveable { mutableStateOf(false) }
    AssistantPromptContext.entries.forEach { scope ->
        val target = when (scope) {
            AssistantPromptContext.GENERAL -> "generalprompt"
            AssistantPromptContext.CHAT -> "chatprompt"
            AssistantPromptContext.VOICE -> "voiceprompt"
            AssistantPromptContext.VISUAL -> "visualprompt"
            AssistantPromptContext.COPY_TEXT -> "copyprompt"
            AssistantPromptContext.TRANSLATE -> "translateprompt"
        }
        if (visibleSections == null || target in visibleSections) PromptSummaryCard(scope.title, scope.detail, anchor(target), "edit-$target") { editorKey = scope.name }
    }
    if (visibleSections == null || "bravetoolprompt" in visibleSections) PromptSummaryCard("Brave AI tool prompt",
        "Guidance for proposing supported Ripple tools. Each proposal is validated and reviewed before it can run.",
        anchor("bravetoolprompt"), "edit-brave-tool-prompt") { braveEditor = true }

    AssistantPromptContext.entries.firstOrNull { it.name == editorKey }?.let { scope ->
        AlertDialog(onDismissRequest = { editorKey = null },
            title = { Text(scope.title) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    AndroidView(factory = { AssistantPromptView(it, scope, editorOnly = true) },
                        modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton(onClick = { editorKey = null },
                modifier = Modifier.testTag("close-assistant-prompt-editor")) { Text("Close") } })
    }
    if (braveEditor) BraveWebsitePromptSettingsDialog { braveEditor = false }
}

@Composable
private fun PromptSummaryCard(title: String, detail: String, modifier: Modifier, editTag: String, edit: () -> Unit) {
    GlassPanel(modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = edit, modifier = Modifier.testTag(editTag)) { Text("Edit prompt") }
        }
    }
}
