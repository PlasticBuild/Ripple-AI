// SPDX-License-Identifier: GPL-3.0-or-later
package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.LocalScenarioSettings

@Composable
internal fun LocalScenarioSettingsControls() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(LocalScenarioSettings.enabled(context)) }
    var thorough by remember { mutableStateOf(LocalScenarioSettings.thorough(context)) }
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Scenario analysis", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(enabled, { enabled = it; LocalScenarioSettings.setEnabled(context, it) })
        }
        Text("Explore possible outcomes using your selected local model. Type ‘Explore scenario:’ followed by your question; attach reference text if useful. Processing stays on your phone. Results are hypothetical, not verified forecasts.", style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("More perspectives")
                Text("Seven model passes instead of three. May take longer and use more battery. A 90-second time budget applies.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(thorough, { thorough = it; LocalScenarioSettings.setThorough(context, it) }, enabled = enabled)
        }
    }
}
