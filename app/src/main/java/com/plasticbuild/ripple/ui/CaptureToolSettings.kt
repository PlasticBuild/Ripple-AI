package com.plasticbuild.ripple.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.CaptureToolPreferences
import com.plasticbuild.ripple.developerOptionsEnabled

@Composable
internal fun CaptureToolSettings() {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    val developer = developerOptionsEnabled()
    var enabled by remember(preferences) { mutableStateOf(CaptureToolPreferences.savedManualControls(context)) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == CaptureToolPreferences.MANUAL_CONTROLS)
                enabled = CaptureToolPreferences.savedManualControls(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    GlassPanel(Modifier.fillMaxWidth().testTag("manual-capture-tool-controls")) {
        Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Manual capture tool buttons", style = MaterialTheme.typography.titleMedium)
                Text("Show Inspect text, Copy table, Formula and arrangement controls in Circle to Search. Off by default.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Copy text chooses the tool for your selection. This switch only adds manual buttons and keeps your saved action order.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, enabled = developer,
                onCheckedChange = { CaptureToolPreferences.setManualControls(context, it) })
        }
    }
}
