package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build

/** Borrowed capture replay. Every draw requires an explicit panel-local clip. */
internal class CaptureBackdropLayer : AutoCloseable {
    private var node: RenderNode? = null
    private var image: Bitmap? = null
    private var width = 0f
    private var height = 0f
    private var radiusX = 0f
    private var radiusY = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun drawPanel(canvas: Canvas, bitmap: Bitmap, imageBounds: RectF, panelClip: Path,
        imageRootToPanel: Matrix, radiusPx: Int) {
        if (radiusPx <= 0 || Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated ||
            bitmap.isRecycled || imageBounds.isEmpty || panelClip.isEmpty ||
            !imageBounds.left.isFinite() || !imageBounds.top.isFinite() ||
            !imageBounds.right.isFinite() || !imageBounds.bottom.isFinite()) {
            if (radiusPx <= 0) close()
            return // The caller already drew the sharp capture. Never repaint it as a fallback.
        }
        var layer = node
        // Record original pixels once. Display zoom must not create a 5x-wide/5x-high
        // offscreen node or rebuild its bitmap display list on every pinch frame.
        if (layer == null || image !== bitmap) {
            close()
            layer = RenderNode("Ripple bounded capture backdrop")
            layer.setPosition(0, 0, bitmap.width, bitmap.height)
            val recording = layer.beginRecording()
            try { recording.drawBitmap(bitmap, 0f, 0f, paint) }
            finally { layer.endRecording() }
            node = layer; image = bitmap; width = bitmap.width.toFloat(); height = bitmap.height.toFloat()
        }
        val scaleX = imageBounds.width() / width
        val scaleY = imageBounds.height() / height
        val requestedX = radiusPx / scaleX
        val requestedY = radiusPx / scaleY
        if (!scaleX.isFinite() || !scaleY.isFinite() || scaleX <= 0f || scaleY <= 0f ||
            !requestedX.isFinite() || !requestedY.isFinite() || requestedX <= 0f || requestedY <= 0f) return
        if (radiusX != requestedX || radiusY != requestedY) {
            layer.setRenderEffect(RenderEffect.createBlurEffect(requestedX, requestedY, Shader.TileMode.CLAMP))
            radiusX = requestedX; radiusY = requestedY
        }
        val save = canvas.save()
        try {
            // Clip before changing coordinates: only this panel's background can change.
            canvas.clipPath(panelClip)
            canvas.concat(imageRootToPanel)
            canvas.clipRect(imageBounds)
            canvas.translate(imageBounds.left, imageBounds.top)
            canvas.scale(scaleX, scaleY)
            canvas.drawRenderNode(layer)
        } finally { canvas.restoreToCount(save) }
    }

    override fun close() {
        node?.discardDisplayList(); node = null; image = null; width = 0f; height = 0f; radiusX = 0f; radiusY = 0f
    }
}
