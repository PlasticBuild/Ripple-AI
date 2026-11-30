/* Copyright (C) 2025 AKS-Labs. PlasticBuild customization, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceShape
import com.plasticbuild.ripple.ui.theme.interfaceSurface
import com.plasticbuild.ripple.ui.theme.interfaceMaterialPalette

/** One material and fixed footprint for Settings, Ghost and New chat. Selection changes ink/rim only. */
@Composable
internal fun HomeHeaderControl(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 48.dp,
    visualSize: Dp = size,
    checked: Boolean? = null,
    onClick: () -> Unit = {},
    onCheckedChange: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val style = LocalInterfaceTheme.current
    val classic = style == ThemeStyle.CLASSIC
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val motion = LocalInterfaceAnimations.current
    val scale by animateFloatAsState(
        if (pressed && motion) { if (classic) .95f else .97f } else 1f,
        if (motion) tween(if (classic) { if (pressed) 100 else 220 } else { if (pressed) 120 else 200 }) else snap(),
        label = "Header control pressure",
    )
    val shape = if (classic) CircleShape else interfaceShape(visualSize / 2)
    val surface = if (classic) {
        val fill = remember(colors.surface, colors.primary) { Brush.linearGradient(listOf(
            colors.surface.copy(alpha = .75f), colors.primary.copy(alpha = .13f), colors.surface.copy(alpha = .42f))) }
        val rim = remember(colors.outlineVariant) { Brush.linearGradient(listOf(
            Color.White.copy(alpha = .4f), colors.outlineVariant.copy(alpha = .12f), Color.White.copy(alpha = .16f))) }
        Modifier.background(fill, shape).border(1.dp, rim, shape)
    } else Modifier.interfaceSurface(shape, InterfaceProminence.CONTROL, pressed)
    val selectedRim = if (checked == true) {
        val stroke = if (style == ThemeStyle.GRAPHITE) {
            val body = interfaceMaterialPalette(style, InterfaceProminence.CONTROL, pressed,
                colors.surface, colors.primary, colors.secondary, colors.tertiary, colors.outline,
                colors.surface.luminance() < .35f).body
            Color(ThemeSupport.structuralOutline(colors.primary.toArgb(), body.toArgb(), colors.onSurface.toArgb()))
        } else colors.primary.copy(alpha = if (enabled) .72f else .32f)
        Modifier.border(1.25.dp, stroke, shape)
    } else Modifier
    val visual = Modifier.size(visualSize).graphicsLayer { scaleX = scale; scaleY = scale }
        .then(selectedRim).then(surface)
    // A smaller decoration never shrinks or offsets the actual clickable/semantic bounds.
    val actionModifier = if (visualSize == size) modifier.then(visual) else modifier.size(size)
    val actionContent: @Composable () -> Unit = {
        if (visualSize == size) content()
        else Box(visual, contentAlignment = Alignment.Center) { content() }
    }
    val actionColors = IconButtonDefaults.iconButtonColors()
    if (checked == null) {
        IconButton(onClick = onClick, modifier = actionModifier, enabled = enabled,
            interactionSource = interaction, colors = actionColors, content = actionContent)
    } else {
        IconToggleButton(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled,
            modifier = actionModifier.semantics { role = Role.Switch }, interactionSource = interaction,
            colors = IconButtonDefaults.iconToggleButtonColors(
                containerColor = actionColors.containerColor,
                contentColor = actionColors.contentColor,
                disabledContainerColor = actionColors.disabledContainerColor,
                disabledContentColor = actionColors.disabledContentColor,
                checkedContainerColor = actionColors.containerColor,
                checkedContentColor = colors.primary,
            ), content = actionContent)
    }
}
