package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Measure the floating header first so initial content clears it in the same frame.
 * Content still receives the full viewport; only its scrollable start is inset.
 */
@Composable
internal fun HomeHeaderOverlay(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    header: @Composable () -> Unit,
    content: @Composable (Dp) -> Unit
) {
    if (!enabled) {
        Box(modifier, contentAlignment = Alignment.TopCenter) { content(0.dp) }
        return
    }
    SubcomposeLayout(modifier) { constraints ->
        val headerPlaceables = subcompose("header", header).map {
            it.measure(constraints.copy(minHeight = 0))
        }
        val headerHeight = headerPlaceables.maxOfOrNull { it.height } ?: 0
        val contentPlaceables = subcompose("content") { content(headerHeight.toDp()) }.map {
            it.measure(constraints)
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            contentPlaceables.forEach { it.placeRelative(0, 0) }
            // Draw and hit-test the controls above the transcript.
            headerPlaceables.forEach { it.placeRelative(0, 0) }
        }
    }
}
