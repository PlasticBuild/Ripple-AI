package com.plasticbuild.ripple.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.CaptureActions
import com.plasticbuild.ripple.CaptureDockSwipeGesture
import com.plasticbuild.ripple.CaptureToolbarPosition
import com.plasticbuild.ripple.CaptureToolbarDock
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.rememberInterfaceAnimations
import kotlin.math.max
import kotlin.math.roundToInt
import com.plasticbuild.ripple.FeedbackHaptics

@Composable
internal fun BoxScope.CaptureToolbarPanel(position: CaptureToolbarPosition, safeInsets: WindowInsets,
    entrance: Float, frameWidth: Dp, headerPosition: CaptureToolbarPosition? = null, headerForcedTop: Boolean = false,
    content: @Composable BoxWithConstraintsScope.() -> Unit) {
    CaptureDockPanel(position, safeInsets, entrance, frameWidth, false, headerForcedTop || (headerPosition?.atTop ?: true), false, content)
}

/** The upper controls remain the same composables, including Ghost state and an open menu. */
@Composable
internal fun BoxScope.CaptureHeaderPanel(position: CaptureToolbarPosition, safeInsets: WindowInsets,
    entrance: Float, forceTop: Boolean = false, content: @Composable RowScope.() -> Unit) {
    CaptureDockPanel(position, safeInsets, entrance, Dp.Infinity, true, true, forceTop) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
private fun BoxScope.CaptureDockPanel(position: CaptureToolbarPosition, safeInsets: WindowInsets,
    entrance: Float, frameWidth: Dp, header: Boolean, headerAtTop: Boolean, forceTop: Boolean,
    content: @Composable BoxWithConstraintsScope.() -> Unit) {
    val top = forceTop || position.atTop
    val context = LocalContext.current
    var gestureSize by remember(position) { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val motion = rememberInterfaceAnimations()
    BoxWithConstraints(Modifier.matchParentSize()) {
    val systemTop = safeInsets.getTop(density)
    val systemBottom = safeInsets.getBottom(density)
    val imeBottom = WindowInsets.ime.getBottom(density)
    val edgeMargin = if (header) 16.dp else 12.dp
    val topY = systemTop + with(density) { (if (header) 16.dp else if (headerAtTop) 76.dp else 12.dp).toPx() }
    val bottomY = (constraints.maxHeight - max(systemBottom, imeBottom) -
        with(density) { (if (header) 16.dp else if (headerAtTop) 12.dp else 76.dp).toPx() } - gestureSize.height).coerceAtLeast(topY)
    // A new capture/viewport/inset geometry starts at its chosen edge. Only docking animates.
    // Header docking also animates the toolbar out of its way, rather than teleporting it.
    val y by key(position, constraints.maxWidth, constraints.maxHeight, gestureSize.height, systemTop, systemBottom, imeBottom) {
        animateFloatAsState(if (top) topY else bottomY,
            animationSpec = if (motion) tween(CaptureToolbarDock.MOVE_DURATION_MS.toInt(), easing = FastOutSlowInEasing) else snap(),
            label = "Capture dock")
    }
    val showGrip = !header && LocalInterfaceTheme.current == ThemeStyle.STUDIO
    val gripColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f)
    BoxWithConstraints(Modifier.align(Alignment.TopCenter)
        .offset { IntOffset(0, y.roundToInt()) }
        .graphicsLayer { translationY = (if (top) -160.dp.toPx() else 160.dp.toPx()) * (1f - entrance); alpha = entrance }
        .windowInsetsPadding(safeInsets.only(WindowInsetsSides.Horizontal))
        .padding(horizontal = edgeMargin)
        .widthIn(max = frameWidth - edgeMargin * 2).fillMaxWidth()
        .then(if (header) Modifier else Modifier.captureChrome(28.dp))
        .onSizeChanged { gestureSize = it }
        .captureVerticalSwipe(enabled = !forceTop) { edge ->
            if (position.atTop != edge) FeedbackHaptics.onToolbarPress(context)
            position.dock(edge)
        }
        .semantics {
            customActions = if (forceTop) emptyList() else listOf(CustomAccessibilityAction(position.moveLabel) {
                FeedbackHaptics.onToolbarPress(context); position.toggle(); true
            })
        }
        .testTag(if (header) "capture-header-panel" else "capture-toolbar-panel")) {
        if (showGrip) {
            CaptureGripMark(Modifier.align(Alignment.TopCenter).padding(top = 4.dp), gripColor)
        }
        if (header) content()
        else BoxWithConstraints(Modifier.padding(horizontal = CaptureActions.HORIZONTAL_PADDING_DP.dp,
            vertical = CaptureActions.VERTICAL_PADDING_DP.dp), content = content)
    }
    }
}

internal val CaptureResultsGripHeight = 24.dp

/** Only this strip owns sheet swipes; scrolling a chat or website stays in that content. */
@Composable
internal fun CaptureResultsGrip(expanded: Boolean, onExpandedChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    Box(Modifier.fillMaxWidth().height(CaptureResultsGripHeight)
        .captureVerticalSwipe { up ->
            if (up != expanded) {
                FeedbackHaptics.onToolbarPress(context)
                onExpandedChange(up)
            }
        }
        .testTag("capture-results-grip"), contentAlignment = Alignment.Center) {
        CaptureGripMark(Modifier, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .65f))
    }
}

@Composable
private fun CaptureGripMark(modifier: Modifier, color: Color) {
    Box(modifier.size(28.dp, 3.dp).background(color, RoundedCornerShape(50)))
}

@Composable
private fun Modifier.captureVerticalSwipe(enabled: Boolean = true, onSwipe: (Boolean) -> Unit): Modifier {
    val currentSwipe by rememberUpdatedState(onSwipe)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val swipe = CaptureDockSwipeGesture(viewConfiguration.touchSlop, 48.dp.toPx())
            swipe.begin(down.position.x, down.position.y)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.size > 1) swipe.block()
                event.changes.firstOrNull { it.id == down.id }?.let { swipe.move(it.position.x, it.position.y) }
                if (swipe.consumed) event.changes.forEach { it.consume() }
                val active = event.changes.any { it.pressed }
                if (!active) swipe.finish()?.let(currentSwipe)
            } while (active)
        }
    }
}
