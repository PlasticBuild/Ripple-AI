package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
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

@Composable
internal fun LocalModelDisplaySettings() {
    val context = LocalContext.current
    val enabled = rememberLocalModelDisplayEnabled()
    Row(Modifier.fillMaxWidth().testTag("show-local-model-enabled")
        .toggleable(enabled, role = Role.Switch) { LocalModelDisplayPreferences.setEnabled(context, it) }
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Show model and compute details", style = MaterialTheme.typography.titleMedium)
            Text("Show the exact model, confirmed runtime, load time and time to first text for this session. Off by default; this changes only the display. Automatic already learns from comparable successful runs and checks memory and heat before admission.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(enabled, onCheckedChange = null)
    }
}

@Composable
internal fun LocalComputeActivity(samples: List<LocalComputeSample>, text: Color) {
    if (samples.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag("local-compute-observations"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        samples.takeLast(3).forEach { sample ->
            Text(sample.backendLabel(), color = text, style = MaterialTheme.typography.labelMedium)
            if (sample.routeReason.isNotEmpty()) Text(sample.routeReason + when (sample.warm) {
                true -> " · warm model"; false -> " · cold model"; null -> ""
            }, color = text.copy(alpha = .76f), style = MaterialTheme.typography.labelSmall)
            val timing = listOfNotNull(
                sample.loadMs?.let { "load ${it} ms" },
                sample.firstTextMs?.let { "dispatch to first text ${it} ms" },
                sample.elapsedMs?.let { "total ${it} ms" },
                sample.outputTokens?.let { "$it output tokens" },
                if (sample.failed) "stopped or failed" else null,
            ).joinToString(" · ")
            if (timing.isNotEmpty()) Text(timing, color = text.copy(alpha = .76f), style = MaterialTheme.typography.labelSmall)
            if (sample.gpuLayers != null) Text("${sample.gpuLayers} Vulkan layers; ${sample.cpuLayers ?: "unknown"} CPU layers",
                color = text.copy(alpha = .76f), style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** Identity comes from the active request, never from a saved choice or global last-used model. */
@Composable
internal fun LocalModelActivity(execution: LocalModelExecution?, enabled: Boolean, busy: Boolean,
    preparing: Boolean, requestPhase: RequestPhase?, providerIsLocal: Boolean, text: Color) {
    if (!enabled || !busy || preparing || requestPhase != RequestPhase.RUNNING || !providerIsLocal || execution == null || !execution.valid()) return
    Column(Modifier.fillMaxWidth().testTag("local-model-activity"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(execution.phase.title,
            color = text.copy(alpha = .76f), style = MaterialTheme.typography.labelSmall)
        Text(execution.name, color = text, style = MaterialTheme.typography.bodySmall)
        if (execution.variant.isNotBlank()) Text(execution.variant, color = text.copy(alpha = .76f),
            style = MaterialTheme.typography.labelSmall)
        if (execution.revision.isNotBlank()) Text(execution.revision, color = text.copy(alpha = .76f),
            style = MaterialTheme.typography.labelSmall)
    }
}
