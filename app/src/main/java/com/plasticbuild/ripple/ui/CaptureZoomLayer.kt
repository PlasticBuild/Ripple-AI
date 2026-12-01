package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import com.plasticbuild.ripple.CaptureZoomTransform
import kotlin.math.hypot

internal val LocalCaptureZoom = staticCompositionLocalOf { 1f }
private class CaptureZoomStream { var active = false; var interrupted = false }

/** Chrome stays outside. Image and selection share this layer and inverse pointer transform. */
@Composable
internal fun CaptureZoomLayer(image: Bitmap, enabled: Boolean, modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit) {
    val viewport = remember(image) { CaptureZoomTransform(image.width, image.height) }
    var revision by remember(image) { mutableIntStateOf(0) }
    val stream = remember(image) { CaptureZoomStream() }
    val zoom = revision.let { viewport.zoom }
    val configuration = LocalViewConfiguration.current
    val selectionConfiguration = remember(configuration, zoom) {
        object : ViewConfiguration by configuration { override val touchSlop = configuration.touchSlop / zoom }
    }
    Box(modifier.fillMaxSize().clipToBounds().captureZoomBackdropViewport(viewport, revision).onSizeChanged {
        if (stream.active) stream.interrupted = true
        if (viewport.resize(it.width.toFloat(), it.height.toFloat())) {
            revision++
        }
    }.pointerInput(image, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            stream.active = true; stream.interrupted = false
            var ownsStream = false
            var firstId: PointerId? = null
            var secondId: PointerId? = null
            var previousX = 0f; var previousY = 0f; var previousSpan = 0f
            try { do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pressed = event.changes.filter { it.pressed }
                if (!stream.interrupted && pressed.size >= 2) {
                    ownsStream = true
                    val first = pressed[0]; val second = pressed[1]
                    val x = (first.position.x + second.position.x) / 2f
                    val y = (first.position.y + second.position.y) / 2f
                    val span = hypot(second.position.x - first.position.x, second.position.y - first.position.y)
                    if (firstId == first.id && secondId == second.id && previousSpan >= 1f && span >= 1f &&
                        viewport.gesture(previousX, previousY, x, y, span / previousSpan)) revision++
                    firstId = first.id; secondId = second.id
                    previousX = x; previousY = y; previousSpan = span
                } else { firstId = null; secondId = null }
                // Initial pass precedes SelectionCanvas: consuming here cancels any started drag.
                // Continue consuming the last finger so lifting it cannot commit a fresh circle.
                if (ownsStream || stream.interrupted) event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
            } finally { stream.active = false; stream.interrupted = false }
        }
    }) {
        CompositionLocalProvider(LocalCaptureZoom provides zoom, LocalViewConfiguration provides selectionConfiguration) {
            Box(Modifier.fillMaxSize().graphicsLayer {
                revision // No resized bitmap or repeated recognition.
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = viewport.zoom; scaleY = viewport.zoom
                translationX = viewport.layerTranslationX; translationY = viewport.layerTranslationY
            }, content = content)
        }
    }
}
