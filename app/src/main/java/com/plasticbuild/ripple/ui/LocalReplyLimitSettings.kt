package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.LocalReplyLimitPreferences

/** Developer control; changing a value never starts or restarts inference. */
@Composable
internal fun LocalReplyLimitSettings() {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf(LocalReplyLimitPreferences.limit(context).toString()) }
    val number = text.toIntOrNull()?.takeIf { it in LocalReplyLimitPreferences.MIN_LIMIT..LocalReplyLimitPreferences.MAX_LIMIT }
    var saved by remember { mutableStateOf(LocalReplyLimitPreferences.limit(context)) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Local reply limit", style = MaterialTheme.typography.titleMedium)
        Text("Ordinary local replies use $saved characters at most. Thinking mode in the chat model menu skips this character limit and allows a larger budget when the conversation fits: up to 1,024 output tokens. The current Gemma NPU pack keeps a smaller 256-token allowance. Small-context models, long conversations and photos may allow less. Context and time limits still apply. Internal decisions keep their existing budgets. Private model reasoning is not displayed.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(text, onValueChange = { if (it.length <= 5) text = it }, singleLine = true,
            label = { Text("Characters (50–8000)") }, isError = number == null,
            supportingText = { Text("Default: 300. Tools and internal decisions keep their required formats.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("local-reply-limit-input"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = number != null && number != saved, onClick = {
                number?.let { LocalReplyLimitPreferences.setLimit(context, it); saved = it }
            }, modifier = Modifier.testTag("local-reply-limit-save")) { Text("Apply") }
            TextButton(onClick = {
                LocalReplyLimitPreferences.setLimit(context, LocalReplyLimitPreferences.DEFAULT_LIMIT)
                saved = LocalReplyLimitPreferences.DEFAULT_LIMIT; text = saved.toString()
            }) { Text("Reset to 300") }
        }
    }
}

/** In-chat control, independent of model selection and safe to change during an active reply. */
@Composable
internal fun LocalThinkingModeMenuRow(onInteraction: () -> Unit = {}) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var thinking by remember(context) { mutableStateOf(LocalReplyLimitPreferences.capture(context).thinking) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == LocalReplyLimitPreferences.THINKING_KEY)
                thinking = LocalReplyLimitPreferences.capture(context).thinking
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Thinking mode", style = MaterialTheme.typography.titleSmall)
            Text("Allow longer local answers when the conversation fits. Up to 1,024 tokens on compatible models. Changes apply to the next reply.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(thinking, onCheckedChange = { onInteraction(); LocalReplyLimitPreferences.setThinking(context, it) },
            modifier = Modifier.testTag("local-thinking-mode").semantics { contentDescription = "Thinking mode for the next local reply" })
    }
}
