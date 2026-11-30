package com.plasticbuild.ripple.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.AccentChoice
import com.plasticbuild.ripple.AppearancePreferences
import com.plasticbuild.ripple.OverlayHazePreferences
import com.plasticbuild.ripple.rememberOverlayHazePreferences
import kotlin.math.roundToInt

@Composable
internal fun CtsRippleAppearanceSettings() {
    val context = LocalContext.current
    val state = rememberOverlayHazePreferences()
    Column {
        RippleEffectToggle("Circle to Search ripple", "A soft wave expands from the center. When edge lighting is also on, the wave reveals the outline as it reaches each edge.",
            state.optionalCtsRipple, "cts-ripple-enabled") { OverlayHazePreferences.setOptionalCtsRipple(context, it) }
        RippleEffectToggle("Circle to Search edge lighting",
            if (state.followAppColors) "A steady outline follows Material You or your chosen app accent. Works with or without the ripple."
            else "A steady outline uses your custom overlay effect accent. Works with or without the ripple.",
            state.ctsEdgeLighting, "cts-edge-lighting-enabled") { OverlayHazePreferences.setCtsEdgeLighting(context, it) }
        RippleEffectToggle("Assistant ripple", "Play the same soft expanding wave when you summon the assistant.",
            state.assistantRipple, "assistant-ripple-enabled") { OverlayHazePreferences.setAssistantRipple(context, it) }
        RippleEffectToggle("Assistant edge lighting", "A quiet, steady outline while the assistant is open. Works with or without the ripple.",
            state.assistantEdgeLighting, "assistant-edge-lighting-enabled") { OverlayHazePreferences.setAssistantEdgeLighting(context, it) }
        Text("System reduced motion, Animations off, and Battery Saver stop the movement. Enabled edge lighting remains still; your choices stay saved.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RippleEffectToggle(title: String, description: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag)
        .toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CtsRippleDeveloperSettings() {
    val context = LocalContext.current
    val state = rememberOverlayHazePreferences()
    val focus = LocalFocusManager.current
    var draft by remember(state.speedMillis) { mutableStateOf(TextFieldValue(state.speedMillis.toString())) }
    val value = draft.text.toIntOrNull()
    val valid = value != null && value in 100..5000
    fun saveSpeed() {
        draft.text.toIntOrNull()?.takeIf { it in 100..5000 }?.let { OverlayHazePreferences.setSpeedMillis(context, it) }
        focus.clearFocus()
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Ripple speed", style = MaterialTheme.typography.titleSmall)
        Slider(value = (value?.takeIf { valid } ?: state.speedMillis).toFloat(),
            onValueChange = { draft = TextFieldValue(it.roundToInt().toString()) },
            onValueChangeFinished = { saveSpeed() }, valueRange = 100f..5000f, steps = 48,
            modifier = Modifier.fillMaxWidth().testTag("cts-ripple-speed-slider").semantics {
                contentDescription = "Ripple speed"
                stateDescription = "${value?.takeIf { valid } ?: state.speedMillis} ms"
            })
        OutlinedTextField(draft, onValueChange = { if (it.text.length <= 5 && it.text.all(Char::isDigit)) draft = it },
            label = { Text("Ripple speed") }, suffix = { Text("ms") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { saveSpeed() }), isError = !valid,
            trailingIcon = { IconButton(onClick = { draft = TextFieldValue("") }, enabled = draft.text.isNotEmpty(),
                modifier = Modifier.testTag("cts-ripple-speed-clear")) { Icon(Icons.Default.Clear, "Clear Ripple speed") } },
            supportingText = { Text("Shared by Circle to Search and the assistant. Center to last corner: 100–5,000 ms. Default: 600 ms. Lower is faster. Drag the slider, or enter an exact value and tap Done or Save.") },
            modifier = Modifier.fillMaxWidth().testTag("cts-ripple-speed").onFocusChanged {
                if (it.isFocused) draft = draft.copy(selection = TextRange(0, draft.text.length))
            })
        TextButton(onClick = { saveSpeed() },
            enabled = valid && value != state.speedMillis, modifier = Modifier.testTag("cts-ripple-speed-save")) { Text("Save speed") }
        EffectIntensitySlider("Edge lighting intensity", state.edgeIntensity, "overlay-edge-intensity") {
            OverlayHazePreferences.setEdgeIntensity(context, it)
        }
        EffectIntensitySlider("Ripple intensity", state.rippleIntensity, "overlay-ripple-intensity") {
            OverlayHazePreferences.setRippleIntensity(context, it)
        }
        Text("Shared by Circle to Search and the assistant. 100% is the maximum strength; 0% hides the effect. Your saved appearance is preserved.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Edge lighting stays still while you read and select. The ripple is a short entrance effect. Your saved colors and intensity stay in place.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
        RippleEffectToggle("Follow app colors for overlay effects",
            "CTS and assistant effects follow Material You or your chosen Appearance accent. Turn off to choose an independent effect color.",
            state.followAppColors, "overlay-effect-follow-app-colors") { OverlayHazePreferences.setFollowAppColors(context, it) }
        if (!state.followAppColors) {
            Text("Custom overlay effect accent", style = MaterialTheme.typography.titleSmall)
            Text("Changes ripple and edge lighting colors only. Your app colors stay as they are.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(Modifier.fillMaxWidth().testTag("overlay-effect-custom-accents"),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AccentChoice.entries.forEach { accent ->
                    FilterChip(selected = state.customEffectAccent == accent.color,
                        onClick = { OverlayHazePreferences.setCustomEffectAccent(context, accent.color) },
                        label = { Text(accent.title) },
                        leadingIcon = { Box(Modifier.size(16.dp).background(Color(accent.color), CircleShape)) },
                        modifier = Modifier.testTag("overlay-effect-accent-${accent.name.lowercase(java.util.Locale.ROOT)}"))
                }
            }
            var hex by remember(state.customEffectAccent) { mutableStateOf(AppearancePreferences.accentHex(state.customEffectAccent)) }
            val parsed = AppearancePreferences.parseAccent(hex)
            HueSaturationColorPicker(color = parsed ?: state.customEffectAccent,
                onColorChange = { hex = AppearancePreferences.accentHex(it) },
                testTagPrefix = "overlay-effect-color-wheel")
            OutlinedTextField(hex, onValueChange = { hex = it.take(7) },
                label = { Text("Overlay effect hex color") }, singleLine = true, isError = parsed == null,
                supportingText = { Text(if (parsed == null) "Enter six hexadecimal digits, such as #2D6586."
                    else "Saved effect accent: ${AppearancePreferences.accentHex(state.customEffectAccent)}") },
                modifier = Modifier.fillMaxWidth().testTag("overlay-effect-accent-hex"))
            TextButton(onClick = { parsed?.let { OverlayHazePreferences.setCustomEffectAccent(context, it) } },
                enabled = parsed != null && parsed != state.customEffectAccent,
                modifier = Modifier.testTag("overlay-effect-accent-apply")) { Text("Apply effect accent") }
        }
    }
}

@Composable
private fun EffectIntensitySlider(title: String, savedPercent: Int, tag: String, onSave: (Int) -> Unit) {
    var draft by remember(savedPercent) { mutableIntStateOf(savedPercent) }
    val displayed = "${draft / 2}" + (if (draft % 2 == 0) "" else ".5") + "%"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(displayed, style = MaterialTheme.typography.labelLarge)
    }
    Slider(value = draft / 2f, onValueChange = { draft = (it * 2).roundToInt() },
        onValueChangeFinished = { if (draft != savedPercent) onSave(draft) }, valueRange = 0f..100f, steps = 39,
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics {
            contentDescription = title
            stateDescription = displayed
        })
}
