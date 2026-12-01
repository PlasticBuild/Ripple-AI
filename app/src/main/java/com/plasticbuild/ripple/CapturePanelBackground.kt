package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import java.util.function.Supplier

/** A native control's background only; children and foreground drawing remain sharp. */
object CapturePanelBackground {
    @JvmStatic fun set(panel: View, imageView: View, bitmap: Bitmap, imageBounds: Supplier<RectF>,
        cornerRadius: Float, foreground: Drawable?) {
        val previous = panel.background as? Background
        if (previous != null && previous.imageView === imageView && previous.bitmap === bitmap) {
            previous.foreground = foreground; previous.cornerRadius = cornerRadius; panel.invalidate(); return
        }
        previous?.close()
        panel.background = Background(panel, imageView, bitmap, imageBounds, cornerRadius, foreground)
    }

    @JvmStatic fun release(panel: View) { (panel.background as? Background)?.close() }

    private class Background(val panel: View, val imageView: View, val bitmap: Bitmap,
        val imageBounds: Supplier<RectF>, var cornerRadius: Float, var foreground: Drawable?) : Drawable(), AutoCloseable {
        private val renderer = CapturedBackdropRenderer(panel)
        private val clip = Path()
        private val transform = Matrix()
        private val sourcePosition = IntArray(2)
        private val panelPosition = IntArray(2)
        private var opacity = 255
        override fun draw(canvas: Canvas) {
            if (opacity == 0) return
            val save = if (opacity == 255) canvas.save() else canvas.saveLayerAlpha(RectF(bounds), opacity)
            try {
                if (imageView.isAttachedToWindow && panel.isAttachedToWindow) {
                    imageView.getLocationOnScreen(sourcePosition); panel.getLocationOnScreen(panelPosition)
                    transform.setTranslate((sourcePosition[0] - panelPosition[0]).toFloat(),
                        (sourcePosition[1] - panelPosition[1]).toFloat())
                    clip.rewind(); clip.addRoundRect(RectF(bounds), cornerRadius, cornerRadius, Path.Direction.CW)
                    renderer.drawPanel(canvas, bitmap, imageBounds.get(), clip, transform)
                }
                foreground?.let { it.bounds = bounds; it.draw(canvas) }
            } finally { canvas.restoreToCount(save) }
        }
        override fun setAlpha(alpha: Int) { opacity = alpha.coerceIn(0, 255); invalidateSelf() }
        override fun getAlpha() = opacity
        override fun setColorFilter(filter: ColorFilter?) { foreground?.colorFilter = filter }
        @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
        override fun close() = renderer.close()
    }
}
