package com.plasticbuild.ripple.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.InterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.rememberInterfaceTheme
import com.plasticbuild.ripple.AccentChoice
import com.plasticbuild.ripple.AppearanceMode
import com.plasticbuild.ripple.AppearancePreferences
import com.plasticbuild.ripple.LocalAppearance

/** Theme switching changes presentation only; it never recreates an Activity or a conversation. */
@Composable
internal fun InterfaceThemePicker() {
    val context = LocalContext.current
    val current = rememberInterfaceTheme()
    val stack = when (current) { ThemeStyle.GRAPHITE -> 8.dp; ThemeStyle.PAPER -> 12.dp; else -> 10.dp }
    val padding = if (current == ThemeStyle.PAPER) 20.dp else 12.dp
    val rowShape = RoundedCornerShape(when (current) { ThemeStyle.GRAPHITE -> 4.dp; ThemeStyle.PAPER -> 20.dp; else -> 18.dp })
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(stack)) {
        Text("Interface theme", style = MaterialTheme.typography.titleMedium)
        Text("Choose the look of your chats, settings and screen controls. All themes share your color preferences below.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(stack)) {
        (listOf(ThemeStyle.STUDIO) + ThemeStyle.entries.filterNot { it == ThemeStyle.STUDIO }).forEach { theme ->
            val selected = current == theme
            val colors = MaterialTheme.colorScheme
            val keyline = if (current == ThemeStyle.GRAPHITE) Color(ThemeSupport.structuralOutline(
                (if (selected) colors.primary else colors.outline).toArgb(),
                colors.surface.toArgb(), colors.onSurface.toArgb()))
            else if (selected) colors.primary else colors.outlineVariant.copy(alpha = .55f)
            Row(Modifier.fillMaxWidth().heightIn(min = if (current == ThemeStyle.PAPER) 56.dp else 48.dp)
                .testTag("interface-theme-${theme.name.lowercase()}")
                .border(if (selected) 2.dp else 1.dp,
                    keyline, rowShape)
                .selectable(selected, role = Role.RadioButton) { InterfaceTheme.set(context, theme) }
                .padding(padding), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ThemeMiniature(theme, Modifier.size(width = 72.dp, height = 76.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(theme.title, style = MaterialTheme.typography.titleSmall)
                    Text(when (theme) {
                        ThemeStyle.CLASSIC -> "The original Ripple glass. Familiar and soft."
                        ThemeStyle.PRISMATIC -> "Sculpted glass, luminous edges and a moving navigation lens."
                        ThemeStyle.MINERAL -> "Matte stone, crisp lines and a calm, solid canvas."
                        ThemeStyle.GRAPHITE -> "Precise panels, compact corners and clear accent lines."
                        ThemeStyle.PAPER -> "Softly rounded cards, layered surfaces and quiet depth."
                        ThemeStyle.STUDIO -> "Flat panels, a quieter chat canvas and a compact navigation bar."
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                RadioButton(selected, onClick = null, modifier = Modifier.size(24.dp))
            }
        }
        }
        Spacer(Modifier.height(4.dp))
        AppearanceControls()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceControls() {
    val context = LocalContext.current
    val appearance = LocalAppearance.current
    AppFontPicker()
    Text("Color mode", style = MaterialTheme.typography.titleMedium)
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        AppearanceMode.entries.forEach { mode ->
            val selected = appearance.mode == mode
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("appearance-mode-${mode.id}")
                .selectable(selected, role = Role.RadioButton) { AppearancePreferences.setMode(context, mode) }
                .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(mode.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                RadioButton(selected, onClick = null)
            }
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("appearance-oled-black")
        .toggleable(appearance.oledBlack, enabled = appearance.dark, role = Role.Switch) { AppearancePreferences.setOledBlack(context, it) }
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("AMOLED black", style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (appearance.dark) 1f else .38f))
            Text("On by default. Applies only in dark mode; your choice is remembered in light mode.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (appearance.dark) 1f else .38f))
        }
        Switch(appearance.oledBlack, onCheckedChange = null, enabled = appearance.dark)
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("appearance-material-you")
        .toggleable(appearance.materialYou, role = Role.Switch) { AppearancePreferences.setMaterialYou(context, it) }
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Material You", style = MaterialTheme.typography.titleMedium)
            Text("Use your phone’s colors. Turn off to choose a custom accent.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(appearance.materialYou, onCheckedChange = null)
    }
    if (!appearance.materialYou) {
        Text("Custom accent", style = MaterialTheme.typography.titleSmall)
        Text("Choose a color. Ripple adjusts its shades to keep controls readable.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(Modifier.fillMaxWidth().selectableGroup().testTag("appearance-custom-accents"),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AccentChoice.entries.forEach { accent ->
                val selected = appearance.accent == accent.color
                Column(Modifier.widthIn(min = 64.dp).testTag("appearance-accent-${accent.name.lowercase()}")
                    .border(if (selected) 2.dp else 1.dp,
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(12.dp))
                    .selectable(selected, role = Role.RadioButton) { AppearancePreferences.setCustomAccent(context, accent.color) }
                    .padding(horizontal = 10.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Canvas(Modifier.size(26.dp)) { drawCircle(Color(accent.color)) }
                    Text(accent.title, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        var hex by remember(appearance.accent) { mutableStateOf(AppearancePreferences.accentHex(appearance.accent)) }
        val parsed = AppearancePreferences.parseAccent(hex)
        HueSaturationColorPicker(
            color = parsed ?: appearance.accent,
            onColorChange = { hex = AppearancePreferences.accentHex(it) },
            testTagPrefix = "appearance-accent",
        )
        OutlinedTextField(hex, { hex = it.take(7) }, Modifier.fillMaxWidth().testTag("appearance-accent-hex"),
            singleLine = true, label = { Text("Custom hex color") }, isError = parsed == null,
            supportingText = { Text(if (parsed == null) "Enter six hexadecimal digits, such as #2D6586." else "Current accent: ${AppearancePreferences.accentHex(appearance.accent)}") })
        TextButton({ parsed?.let { AppearancePreferences.setCustomAccent(context, it) } },
            enabled = parsed != null && parsed != appearance.accent,
            modifier = Modifier.testTag("appearance-accent-apply")) { Text("Apply accent") }
    }
}

/** Small code-drawn swatches: no downloaded artwork, thumbnail allocations, or idle effects. */
@Composable
private fun ThemeMiniature(theme: ThemeStyle, modifier: Modifier) {
    val dark = LocalAppearance.current.dark
    val colors = MaterialTheme.colorScheme
    val dynamic = colors.primary
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val mineral = theme == ThemeStyle.MINERAL
        val prismatic = theme == ThemeStyle.PRISMATIC
        val graphite = theme == ThemeStyle.GRAPHITE
        val paper = theme == ThemeStyle.PAPER
        val ink = colors.onSurface
        val base = when (theme) {
            ThemeStyle.CLASSIC -> colors.surfaceContainerHigh
            ThemeStyle.PRISMATIC -> colors.surfaceContainerLow
            ThemeStyle.MINERAL -> colors.surfaceContainer
            ThemeStyle.GRAPHITE -> colors.surface
            ThemeStyle.PAPER -> colors.surfaceContainerHigh
            ThemeStyle.STUDIO -> colors.surfaceContainer
        }
        val radius = CornerRadius(when { graphite -> 4.dp.toPx(); mineral -> 8.dp.toPx(); paper -> 18.dp.toPx(); else -> 14.dp.toPx() })
        if (paper) drawRoundRect(ink.copy(alpha = .08f), Offset(2.dp.toPx(), 2.dp.toPx()), Size(w - 2.dp.toPx(), h - 2.dp.toPx()), radius)
        drawRoundRect(base, cornerRadius = radius)
        if (graphite) drawRoundRect(Color(ThemeSupport.structuralOutline(colors.outline.toArgb(), base.toArgb(), ink.toArgb())),
            cornerRadius = radius, style = Stroke(1.dp.toPx()))
        if (prismatic) drawRoundRect(Brush.radialGradient(listOf(colors.tertiary.copy(alpha = .24f), Color.Transparent), Offset(w, 0f), w), cornerRadius = radius)
        drawRoundRect(ink.copy(alpha = .8f), Offset(w * .15f, h * .16f), Size(w * .38f, 3.dp.toPx()), CornerRadius(2.dp.toPx()))
        val messageRadius = CornerRadius(if (graphite) 4.dp.toPx() else if (paper) 9.dp.toPx() else 6.dp.toPx())
        drawRoundRect(ink.copy(alpha = .11f), Offset(w * .15f, h * .30f), Size(w * .57f, h * .14f), messageRadius)
        drawRoundRect(dynamic.copy(alpha = .24f), Offset(w * .36f, h * .49f), Size(w * .49f, h * .12f), messageRadius)
        val rail = if (prismatic) colors.primary else if (mineral) ink.copy(alpha = .12f) else dynamic.copy(alpha = .20f)
        drawRoundRect(rail, Offset(w * .09f, h * .73f), Size(w * .82f, h * .19f), CornerRadius(if (graphite || mineral) 4.dp.toPx() else h))
        val lensX = w * .35f
        if (prismatic) {
            drawRoundRect(Color.Black.copy(alpha = .18f), Offset(lensX, h * .72f), Size(w * .30f, h * .23f), CornerRadius(7.dp.toPx()))
            drawRoundRect(Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) .24f else .65f), colors.tertiary.copy(alpha = .25f), Color.White.copy(alpha = .12f))), Offset(lensX, h * .68f), Size(w * .30f, h * .23f), CornerRadius(7.dp.toPx()))
            drawRoundRect(Color.White.copy(alpha = .8f), Offset(lensX, h * .68f), Size(w * .30f, h * .23f), CornerRadius(7.dp.toPx()), style = Stroke(1.dp.toPx()))
        } else if (graphite) drawRoundRect(dynamic, Offset(lensX, h * .88f), Size(w * .30f, 2.dp.toPx()), CornerRadius(1.dp.toPx()))
        else drawRoundRect(dynamic.copy(alpha = .5f), Offset(lensX, h * .755f), Size(w * .30f, h * .14f), CornerRadius(if (mineral) 3.dp.toPx() else h))
        for (x in listOf(.23f, .50f, .77f)) drawCircle(if (prismatic) colors.onPrimary else ink, 2.dp.toPx(), Offset(w * x, h * .82f))
    }
}
