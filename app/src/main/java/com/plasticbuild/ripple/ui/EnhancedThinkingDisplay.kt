package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.*

/** Only the app-owned status channel and tool metadata may be projected here. */
internal object EnhancedThinkingProjection {
    const val MAX_STAGES = 12
    const val MAX_STAGE_LENGTH = 180
    private val knownTools = setOf("Document tools", "PDF editor", "Local image tools", "Local file tools",
        "Local utilities", "Chat search", "Lumo image tools", "Online image generation", "Image search",
        "Maps", "Object detector", "Device clock", "Weather", "Location", "Web search",
        "Brave", "DuckDuckGo", "Google")
    private val unsafeStage = Regex("https?://|<think|reasoning_content", RegexOption.IGNORE_CASE)

    fun lines(stages: List<String>, events: List<ToolEvent>, preparing: Boolean = false,
        running: Boolean = true): List<String> {
        if (!running) return emptyList()
        if (preparing) return listOf("Preparing attachment")
        val status = stages.takeLast(MAX_STAGES).asSequence().map(String::trim).filter { it.isNotEmpty() &&
            it.none(Char::isISOControl) && !unsafeStage.containsMatchIn(it) }
            .map { it.take(MAX_STAGE_LENGTH) }.fold(mutableListOf<String>()) { rows, next ->
                if (rows.lastOrNull() != next) rows.add(next)
                rows
            }.takeLast(MAX_STAGES)
        val tools = events.takeLast(ChatRequestState.MAX_EVENTS).map { event ->
            val name = event.name.takeIf { it in knownTools } ?: "Assistant tool"
            val phase = when (event.phase) {
                ToolPhase.STARTED -> "Started"
                ToolPhase.SUCCEEDED -> "Completed"
                ToolPhase.FAILED -> "Failed"
                ToolPhase.CANCELLED -> "Canceled"
            }
            "$name · $phase"
        }
        return status + tools
    }
}

@Composable
internal fun EnhancedThinkingSettings() {
    val context = LocalContext.current
    val enabled = rememberEnhancedThinkingEnabled()
    Row(Modifier.fillMaxWidth().testTag("enhanced-thinking-enabled")
        .toggleable(enabled, role = Role.Switch) { EnhancedThinkingPreferences.setEnabled(context, it) }
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Enhanced thinking display", style = MaterialTheme.typography.titleMedium)
            Text("Show high-level processing and tool activity for the current request. This does not reveal a model's private reasoning or change how it answers.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(enabled, onCheckedChange = null)
    }
}

@Composable
internal fun EnhancedThinkingActivity(stages: List<String>, events: List<ToolEvent>, text: Color,
    preparing: Boolean = false, running: Boolean = true, modifier: Modifier = Modifier) {
    if (!running) return
    val lines = EnhancedThinkingProjection.lines(stages, events, preparing, running)
    Column(modifier.fillMaxWidth().testTag("enhanced-thinking-activity"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Activity", color = text, style = MaterialTheme.typography.labelLarge)
        Text("High-level processing and tool activity", color = text.copy(alpha = .76f), style = MaterialTheme.typography.bodySmall)
        if (lines.isNotEmpty()) Column(Modifier.fillMaxWidth().heightIn(max = 176.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEach { Text(it, color = text, style = MaterialTheme.typography.bodyMedium) }
        }
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
