package com.plasticbuild.ripple.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import com.plasticbuild.ripple.CaptureChromeDrawable
import com.plasticbuild.ripple.LocalAppearance
import com.plasticbuild.ripple.LocalCaptureEffectFrame
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ui.theme.interfaceShape

private class CaptureChromePosition { var coordinates: LayoutCoordinates? = null }

/** Exact counterpart of the native held-preview controls, including the first frame. */
@Composable
internal fun Modifier.captureChrome(radius: Dp, compact: Boolean = true): Modifier {
    val context = LocalContext.current
    val contrast = MaterialTheme.colorScheme.surface.copy(alpha = .62f)
    val pixels = with(LocalDensity.current) { radius.toPx() }
    val appearance = LocalAppearance.current
    val theme = LocalInterfaceTheme.current
    val frame = LocalCaptureEffectFrame.current
    val position = remember { CaptureChromePosition() }
    val material = remember(context, appearance, theme, pixels) { CaptureChromeDrawable(context, pixels) }
    return capturePanelBackdrop(radius).onGloballyPositioned { position.coordinates = it }.drawWithCache {
        material.setBounds(0, 0, size.width.toInt(), size.height.toInt())
        onDrawBehind {
            // Only back the labels and controls. Keep the full screenshot visible through the sheet.
            if (compact) drawRoundRect(contrast, cornerRadius = androidx.compose.ui.geometry.CornerRadius(pixels))
            val root = frame?.viewport
            // One draw-only read of the shared absolute clock, with immediate
            // normal chrome for no-ripple/reduced-motion/finished sessions.
            var waveRadius = frame?.chromeRadius(root?.size?.width?.toFloat() ?: 0f,
                root?.size?.height?.toFloat() ?: 0f) ?: Float.POSITIVE_INFINITY
            var center = Offset.Zero
            if (waveRadius.isFinite()) {
                val control = position.coordinates
                // Layout callbacks precede drawing. Until both coordinates are known,
                // keep the decorative rim quiet, while body/icons/base outline remain.
                val screenRadius = waveRadius
                waveRadius = 0f
                if (root?.isAttached == true && control?.isAttached == true) {
                    val rootCenter = Offset(root.size.width * .5f, root.size.height * .5f)
                    center = control.localPositionOf(root, rootCenter)
                    // The shared press treatment uses a uniform scale. Account for
                    // it and translations/insets in actual local coordinates.
                    val unit = control.localPositionOf(root, rootCenter + Offset(1f, 0f))
                    waveRadius = screenRadius * (unit - center).getDistance()
                }
            }
            drawIntoCanvas { material.draw(it.nativeCanvas, center.x, center.y, waveRadius) }
        }
    }
}

/** Shared footprint, glass, corner shape, icon slot and press treatment for CTS/assistant controls. */
@Composable
internal fun CaptureRoundControl(modifier: Modifier = Modifier, enabled: Boolean = true,
    checked: Boolean? = null, onClick: () -> Unit = {}, onCheckedChange: (Boolean) -> Unit = {},
    content: @Composable BoxScope.() -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val motion = LocalInterfaceAnimations.current
    val scale by animateFloatAsState(if (pressed && motion) .98f else 1f,
        if (motion) tween(if (pressed) 120 else 180) else snap(), label = "Capture control pressure")
    val action = if (checked != null) Modifier.toggleable(checked, enabled = enabled,
        interactionSource = interaction, indication = LocalIndication.current, role = Role.Switch,
        onValueChange = onCheckedChange)
    else Modifier.clickable(enabled = enabled, interactionSource = interaction, indication = LocalIndication.current,
        role = Role.Button, onClick = onClick)
    Box(modifier.size(48.dp).graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp)).captureChrome(14.dp).then(action),
        contentAlignment = Alignment.Center, content = content)
}

/** The same icon slot for capture headers and the assistant's photo/screen/voice actions. */
@Composable
internal fun CaptureIconControl(icon: ImageVector, label: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, onClick: () -> Unit) {
    CaptureRoundControl(modifier, enabled = enabled, onClick = onClick) {
        Icon(icon, label, Modifier.size(26.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .45f))
    }
}
