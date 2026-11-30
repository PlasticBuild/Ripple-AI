package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackgroundAnalysisSettings() {
    val context = LocalContext.current
    val records by ProviderRegistry.records.collectAsStateWithLifecycle()
    var options by remember { mutableStateOf(LumoBackgroundSettings.options(context)) }
    LaunchedEffect(context) { ProviderRegistry.refresh(context) }
    val chosen = records.firstOrNull { it.id == options.providerId && it.enabled }
    GlassPanel {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row {
                Text("Background AI analysis", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(options.enabled, { LumoBackgroundSettings.setEnabled(context, it); options = options.copy(enabled = it) },
                    modifier = Modifier.testTag("background-analysis-enabled"))
            }
            Text("Analyze one frozen Circle to Search capture. Local AI stays on device; online providers receive recognized text, or the screenshot for Explain screen. Off by default and never runs in Ghost mode.", style = MaterialTheme.typography.bodySmall)
            if (options.enabled) {
                Text("Analysis provider", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    records.filter { it.enabled }.forEach { record ->
                        FilterChip(options.providerId == record.id, {
                            LumoBackgroundSettings.setProvider(context, record.id)
                            options = options.copy(providerId = record.id)
                        }, label = { Text(record.title) }, modifier = Modifier.testTag("background-provider-${record.id}"))
                    }
                }
                if (chosen == null) Text("The selected provider is unavailable. Choose a provider to resume background analysis.", color = MaterialTheme.colorScheme.error)
                Text("Analysis type", style = MaterialTheme.typography.titleSmall)
                LumoBackgroundMode.entries.forEach { mode ->
                    val supported = chosen?.let { LumoBackgroundSettings.supports(it, mode) } == true
                    Row {
                        RadioButton(options.mode == mode, onClick = {
                            LumoBackgroundSettings.setMode(context, mode); options = options.copy(mode = mode)
                        }, enabled = supported)
                        Text(mode.title, Modifier.padding(top = 12.dp), color = if (supported) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (chosen != null && !LumoBackgroundSettings.supports(chosen, options.mode))
                    Text("This provider cannot analyze images. Choose Smart Scan or Summarize text; the screenshot will not be uploaded.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
