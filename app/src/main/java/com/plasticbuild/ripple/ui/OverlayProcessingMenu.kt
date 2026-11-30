package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.plasticbuild.ripple.InterfaceAnimationToggle
import com.plasticbuild.ripple.ThemeSupport

/** Measured against the capture window, not the display's maximum size. */
@Composable
internal fun OverlayOptionsMenu(
    availableWidth: Dp,
    availableHeight: Dp,
    onDismiss: () -> Unit,
    onSettings: () -> Unit,
    braveWebsite: com.plasticbuild.ripple.BraveWebsiteBroker? = null,
    onSaveCapture: (() -> Unit)? = null,
    saveCaptureEnabled: Boolean = true,
    onFindScreen: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val safeDrawing = WindowInsets.safeDrawing
    val insets = OverlayMenuInsets(safeDrawing.getLeft(density, direction), safeDrawing.getTop(density),
        safeDrawing.getRight(density, direction), safeDrawing.getBottom(density))
    val gap = with(density) { 8.dp.roundToPx() }
    val bounds = overlayMenuBounds(with(density) { IntSize(availableWidth.roundToPx(), availableHeight.roundToPx()) }, insets, gap)
    val position = remember(insets, gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize,
                layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset =
                overlayMenuPosition(anchorBounds, overlayMenuBounds(windowSize, insets, gap), popupContentSize, layoutDirection, gap)
        }
    }
    val text = Color(ThemeSupport.text(LocalContext.current))
    Popup(popupPositionProvider = position, onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true, clippingEnabled = true)) {
        Column(Modifier.width(with(density) { bounds.width.toDp() }.coerceAtMost(260.dp))
            .heightIn(max = with(density) { bounds.height.toDp() })
            .glass(24.dp).verticalScroll(rememberScrollState()).padding(12.dp)) {
            TextButton(onClick = onSettings, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Settings, "Open app", tint = text)
                Spacer(Modifier.width(10.dp))
                Text("Open Ripple", color = text, modifier = Modifier.weight(1f))
            }
            onSaveCapture?.let { save ->
                TextButton(onClick = save, enabled = saveCaptureEnabled, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.SaveAlt, null, tint = if (saveCaptureEnabled) text else text.copy(alpha = .38f))
                    Spacer(Modifier.width(10.dp))
                    Text(if (saveCaptureEnabled) "Save capture" else "Saving capture…", modifier = Modifier.weight(1f))
                }
            }
            InterfaceAnimationToggle(Modifier.fillMaxWidth())
            onFindScreen?.let { find ->
                TextButton(onClick = find, modifier = Modifier.fillMaxWidth()) { Text("Find on screen · LOCUS") }
            }
            braveWebsite?.let { com.plasticbuild.ripple.BraveWebsiteMenuItems(it, onDismiss) }
        }
    }
}

internal data class OverlayMenuInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal fun overlayMenuBounds(window: IntSize, insets: OverlayMenuInsets, margin: Int): IntRect {
    val width = window.width.coerceAtLeast(1)
    val height = window.height.coerceAtLeast(1)
    val left = (insets.left.coerceAtLeast(0) + margin.coerceAtLeast(0)).coerceAtMost(width - 1)
    val top = (insets.top.coerceAtLeast(0) + margin.coerceAtLeast(0)).coerceAtMost(height - 1)
    val right = (width - insets.right.coerceAtLeast(0) - margin.coerceAtLeast(0)).coerceIn(left + 1, width)
    val bottom = (height - insets.bottom.coerceAtLeast(0) - margin.coerceAtLeast(0)).coerceIn(top + 1, height)
    return IntRect(left, top, right, bottom)
}

internal fun overlayMenuPosition(anchor: IntRect, safe: IntRect, popup: IntSize,
    direction: LayoutDirection, gap: Int): IntOffset {
    val x = if (direction == LayoutDirection.Ltr) anchor.right - popup.width else anchor.left
    val maxX = (safe.right - popup.width).coerceAtLeast(safe.left)
    val maxY = (safe.bottom - popup.height).coerceAtLeast(safe.top)
    // Usually directly below the three dots; short windows move the scrollable pane upward.
    return IntOffset(x.coerceIn(safe.left, maxX), (anchor.bottom + gap).coerceIn(safe.top, maxY))
}
