package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.AskBraveBrowser

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.BraveWebsitePromptSettings

@Composable
internal fun BraveWebsiteSettingsPanel() {
    GlassPanel(Modifier.fillMaxWidth().testTag("brave-website-settings")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(AskBraveBrowser.NAME, style = MaterialTheme.typography.titleLarge)
            Text("Uses the public Brave AI website. No API key is needed. Your approved requests are processed online under Brave's privacy policy.",
                style = MaterialTheme.typography.bodySmall)
            Text("Choose Brave in the Copy Text or Translate defaults above, or in a tool for the current capture. These choices do not grant online approval.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Caller exposes this editor from unlocked Developer settings only. */
@Composable
internal fun BraveWebsitePromptSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var draft by remember(context) { mutableStateOf(BraveWebsitePromptSettings.get(context)) }
    var resetOnApply by remember(context) { mutableStateOf(false) }
    val valid = BraveWebsitePromptSettings.valid(draft)
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Brave AI tool prompt") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Edit the guidance for proposing Ripple utilities. The bridge still enforces supported capabilities, one bounded request and human review. Editing this text cannot grant tool permissions.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(draft, { draft = it.take(BraveWebsitePromptSettings.MAX_CHARS); resetOnApply = false },
                    label = { Text("Tool guidance") }, minLines = 6, maxLines = 14,
                    isError = !valid,
                    supportingText = { Text("${draft.length}/${BraveWebsitePromptSettings.MAX_CHARS} characters") },
                    modifier = Modifier.fillMaxWidth().testTag("brave-tool-prompt"))
                if (!valid) Text("Enter nonblank guidance within the limit, without control characters.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { draft = BraveWebsitePromptSettings.DEFAULT; resetOnApply = true },
                    modifier = Modifier.testTag("brave-tool-prompt-reset")) { Text("Use default") }
            }
        },
        confirmButton = { TextButton(onClick = {
            if (resetOnApply) { BraveWebsitePromptSettings.reset(context); onDismiss() }
            else if (BraveWebsitePromptSettings.set(context, draft)) onDismiss()
        }, enabled = valid, modifier = Modifier.testTag("brave-tool-prompt-apply")) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("brave-tool-prompt-cancel")) { Text("Cancel") } })
}
