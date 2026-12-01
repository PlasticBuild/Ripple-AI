package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.AppearancePreferences
import com.plasticbuild.ripple.LocalAppearance
import kotlin.math.roundToInt

@Composable
internal fun BackdropBlurSettings() {
    val context = LocalContext.current
    val saved = LocalAppearance.current.blurDp
    var amount by remember(saved) { mutableFloatStateOf(saved.toFloat()) }
    GlassPanel(Modifier.fillMaxWidth().testTag("appearance-blur")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Blur", style = MaterialTheme.typography.titleMedium)
            Text("Blur behind captured-screen panels and controls, including with Battery Saver. Captured screens and text stay sharp. 0 keeps the current appearance. Requires supported Android 12+ graphics. Android may still disable blur behind separate windows and dialogs, including in Battery Saver.",
                style = MaterialTheme.typography.bodySmall)
            Text("${amount.roundToInt()}", style = MaterialTheme.typography.labelLarge)
            Slider(amount, { amount = it }, valueRange = 0f..32f, steps = 31,
                onValueChangeFinished = { AppearancePreferences.setBlurDp(context, amount.roundToInt()) },
                modifier = Modifier.testTag("appearance-blur-slider"))
        }
    }
}
