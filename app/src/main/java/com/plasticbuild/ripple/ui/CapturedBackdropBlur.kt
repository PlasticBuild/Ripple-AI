package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.BackdropBlurPolicy
import com.plasticbuild.ripple.CaptureBackdropLayer
import com.plasticbuild.ripple.CaptureImageGeometry
import com.plasticbuild.ripple.CaptureZoomTransform
import com.plasticbuild.ripple.LocalAppearance
import com.plasticbuild.ripple.ui.theme.interfaceShape

private val LocalCaptureBackdrop = staticCompositionLocalOf<CaptureBackdropState?> { null }

internal fun captureBackdropVisible(state: Lifecycle.State): Boolean = state.isAtLeast(Lifecycle.State.STARTED)

/** One borrowed capture, shared by bounded surfaces. The main Image is always drawn normally. */
@Composable
internal fun CaptureBackdrop(bitmap: Bitmap?, content: @Composable () -> Unit) {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val amount = LocalAppearance.current.blurDp
    val density = LocalDensity.current.density
    val backdrop = remember(bitmap, view) { bitmap?.let { CaptureBackdropState(it, view) } }
    val active = bitmap != null && amount > 0 && captureBackdropVisible(lifecycleState)
    // This is our held bitmap drawn only behind clipped controls, not Android's
    // cross-window compositor. Battery Saver does not need to turn this path off.
    // A translucent share chooser pauses its owner while the capture remains visible.
    // Keep that visible backdrop stable; stopping or disposing still releases it.
    val radius = BackdropBlurPolicy.captureRadiusPx(amount, density, active, Build.VERSION.SDK_INT)
    SideEffect { backdrop?.radius = radius; if (radius == 0) backdrop?.layer?.close() }
    DisposableEffect(backdrop) { onDispose { backdrop?.layer?.close() } }
    CompositionLocalProvider(LocalCaptureBackdrop provides backdrop, content = content)
}

/** Apply to the exact viewport used by the centered-fit captured Image. */
@Composable
internal fun Modifier.captureBackdropViewport(): Modifier {
    val backdrop = LocalCaptureBackdrop.current ?: return this
    return onGloballyPositioned { backdrop.viewport = it }
}

/** The exact untransformed viewport and image transform used by the capture zoom layer. */
@Composable
internal fun Modifier.captureZoomBackdropViewport(zoom: CaptureZoomTransform, revision: Int): Modifier {
    val backdrop = LocalCaptureBackdrop.current ?: return this
    SideEffect { backdrop.zoom = zoom; backdrop.zoomRevision = revision }
    DisposableEffect(backdrop, zoom) {
        onDispose { if (backdrop.zoom === zoom) { backdrop.zoom = null; backdrop.zoomViewport = null; backdrop.zoomRevision++ } }
    }
    return onGloballyPositioned { backdrop.zoomViewport = it }
}

private class PanelPosition { var coordinates: LayoutCoordinates? = null }

/** Replays only a clipped background, before the material, text, selection or touch controls. */
@Composable
internal fun Modifier.capturePanelBackdrop(cornerRadius: Dp): Modifier {
    val backdrop = LocalCaptureBackdrop.current ?: return this
    val view = LocalView.current
    // A real dialog retains its bounded compositor blur instead of replaying the capture twice.
    if (dialogWindow(view) != null) return this
    val shape = interfaceShape(cornerRadius)
    val position = remember { PanelPosition() }
    return onGloballyPositioned { position.coordinates = it }.drawWithCache {
        val path = Path()
        when (val outline = shape.createOutline(size, layoutDirection, this)) {
            is Outline.Rectangle -> path.addRect(outline.rect.left, outline.rect.top, outline.rect.right, outline.rect.bottom, Path.Direction.CW)
            is Outline.Rounded -> outline.roundRect.let { r -> path.addRoundRect(r.left, r.top, r.right, r.bottom,
                floatArrayOf(r.topLeftCornerRadius.x, r.topLeftCornerRadius.y, r.topRightCornerRadius.x, r.topRightCornerRadius.y,
                    r.bottomRightCornerRadius.x, r.bottomRightCornerRadius.y, r.bottomLeftCornerRadius.x, r.bottomLeftCornerRadius.y), Path.Direction.CW) }
            is Outline.Generic -> path.set(outline.path.asAndroidPath())
        }
        onDrawBehind { position.coordinates?.let { backdrop.draw(drawContext.canvas.nativeCanvas, it, view, path) } }
    }
}

private class CaptureBackdropState(val bitmap: Bitmap, val rootView: View) {
    val layer = CaptureBackdropLayer()
    var radius by mutableIntStateOf(0)
    var viewport: LayoutCoordinates? = null
    var zoomViewport: LayoutCoordinates? = null
    var zoom: CaptureZoomTransform? = null
    var zoomRevision by mutableIntStateOf(0)
    private val transform = Matrix()
    private val matrixValues = FloatArray(9)
    private val rootScreen = IntArray(2)
    private val rootWindow = IntArray(2)
    private val panelScreen = IntArray(2)
    private val panelWindow = IntArray(2)
    private val imageBounds = RectF()

    fun draw(canvas: android.graphics.Canvas, panel: LayoutCoordinates, panelView: View, clip: Path) {
        val amount = radius // Draw-only state read invalidates surfaces when the preference/lifecycle changes.
        zoomRevision // Repaint existing clipped panels when the displayed image moves.
        val displayedZoom = zoom?.takeIf { zoomViewport?.isAttached == true }
        val root = (if (displayedZoom != null) zoomViewport else viewport) ?: return
        if (amount == 0 || bitmap.isRecycled || !root.isAttached || !panel.isAttached ||
            root.size.width <= 0 || root.size.height <= 0 || !rootView.isShown || rootView.windowVisibility != View.VISIBLE) return
        rootView.getLocationOnScreen(rootScreen); rootView.getLocationInWindow(rootWindow)
        panelView.getLocationOnScreen(panelScreen); panelView.getLocationInWindow(panelWindow)
        fun local(point: Offset): Offset {
            val window = root.localToWindow(point)
            return panel.windowToLocal(window + Offset((rootScreen[0] - rootWindow[0] - panelScreen[0] + panelWindow[0]).toFloat(),
                (rootScreen[1] - rootWindow[1] - panelScreen[1] + panelWindow[1]).toFloat()))
        }
        try {
            val origin = local(Offset.Zero); val x = local(Offset(1f, 0f)); val y = local(Offset(0f, 1f))
            matrixValues[0] = x.x - origin.x; matrixValues[1] = y.x - origin.x; matrixValues[2] = origin.x
            matrixValues[3] = x.y - origin.y; matrixValues[4] = y.y - origin.y; matrixValues[5] = origin.y
            matrixValues[6] = 0f; matrixValues[7] = 0f; matrixValues[8] = 1f
            if (matrixValues.any { !it.isFinite() }) return
            transform.setValues(matrixValues)
            if (displayedZoom != null) imageBounds.set(displayedZoom.left, displayedZoom.top, displayedZoom.right, displayedZoom.bottom)
            else {
                val image = CaptureImageGeometry(bitmap.width, bitmap.height, root.size.width.toFloat(), root.size.height.toFloat())
                imageBounds.set(image.left, image.top, image.viewX(bitmap.width), image.viewY(bitmap.height))
            }
            layer.drawPanel(canvas, bitmap, imageBounds, clip, transform, amount)
        } catch (_: IllegalStateException) { /* A disappearing layout has no backdrop to repaint. */ }
    }
}
