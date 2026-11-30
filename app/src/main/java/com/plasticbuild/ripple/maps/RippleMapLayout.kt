/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints

/** Controls scroll independently; the native map keeps the same composition slot on reflow. */
@Composable
internal fun RippleMapLayout(
    modifier: Modifier = Modifier,
    controls: @Composable ColumnScope.() -> Unit,
    mapContent: @Composable BoxScope.() -> Unit
) {
    val scroll = rememberScrollState()
    // A stable two-child Layout avoids removing/reparenting AndroidView when crossing the
    // breakpoint. Only its measured size/placement changes; no renderer/lifecycle callback does.
    Layout(modifier = modifier, content = {
        Column(Modifier.verticalScroll(scroll), content = controls)
        Box(content = mapContent)
    }) { children, constraints ->
        require(constraints.hasBoundedWidth && constraints.hasBoundedHeight)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val geometry = MapPanelGeometry.forWindow(width, height, density)
        val controlsPlaceable = children[0].measure(Constraints(
            minWidth = geometry.controlsWidth, maxWidth = geometry.controlsWidth,
            minHeight = if (geometry.sideBySide) height else 0, maxHeight = geometry.controlsMaxHeight
        ))
        val mapWidth = if (geometry.sideBySide) width - controlsPlaceable.width else width
        val mapHeight = if (geometry.sideBySide) height else height - controlsPlaceable.height
        val mapPlaceable = children[1].measure(Constraints.fixed(mapWidth, mapHeight))
        layout(width, height) {
            controlsPlaceable.placeRelative(0, 0)
            mapPlaceable.placeRelative(if (geometry.sideBySide) controlsPlaceable.width else 0,
                if (geometry.sideBySide) 0 else controlsPlaceable.height)
        }
    }
}
