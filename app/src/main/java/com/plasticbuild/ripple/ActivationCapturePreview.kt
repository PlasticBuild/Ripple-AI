package com.plasticbuild.ripple

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import androidx.core.graphics.PathParser
import androidx.compose.ui.graphics.toArgb
import com.plasticbuild.ripple.ui.theme.rippleColorScheme
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.BuildConfig
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min

/**
 * Display-only first frame of a bottom-edge hold. A small native View avoids
 * starting a second Compose host while Android is restoring the source task.
 * The real, interactive capture Activity takes over after release. This window
 * never owns touches, starts models, or submits online work.
 */
internal class ActivationCapturePreview(private val context: Context,
    private val manager: WindowManager) : Closeable {
    private var view: HeldChromeView? = null
    val visible get() = view?.isAttachedToWindow == true

    fun show(bitmap: Bitmap, gateDownUptimeMs: Long = 0L, screenshotReadyUptimeMs: Long = 0L): Boolean {
        if (bitmap.isRecycled) return false
        close()
        val content = HeldChromeView(context, bitmap, displayInsets(), gateDownUptimeMs, screenshotReadyUptimeMs)
        val params = WindowManager.LayoutParams(-1, -1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "Ripple held capture preview"
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return try {
            manager.addView(content, params)
            view = content
            true
        } catch (_: RuntimeException) {
            content.release()
            runCatching { manager.removeViewImmediate(content) }
            false
        }
    }

    private fun displayInsets(): ChromeInsets {
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            // This full-display window deliberately receives zero root insets.
            // Its controls must use the same system-bar geometry as the Activity.
            val insets = manager.maximumWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return ChromeInsets(insets.left, insets.top, insets.right, insets.bottom)
        }
        fun dimension(name: String): Int {
            val id = context.resources.getIdentifier(name, "dimen", "android")
            return if (id == 0) 0 else context.resources.getDimensionPixelSize(id)
        }
        return ChromeInsets(0, dimension("status_bar_height"), 0, dimension("navigation_bar_height"))
    }

    override fun close() {
        val content = view; view = null
        content?.release()
        if (content != null) runCatching { manager.removeViewImmediate(content) }
        // BitmapRepository owns the capture. Never recycle it from the preview.
    }

    private data class ChromeInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Cached paints, paths and shaders; only the bounded entrance redraws. */
    private class HeldChromeView(context: Context, private val bitmap: Bitmap,
        private val insets: ChromeInsets, private val downAt: Long, private val readyAt: Long) : View(context) {
        private val density = resources.displayMetrics.density
        private val scaledDensity = resources.displayMetrics.scaledDensity
        private val theme = InterfaceTheme.current(context)
        private val accent = ThemeSupport.accent(context)
        private val secondary = ThemeSupport.secondaryAccent(context)
        private val tertiary = ThemeSupport.tertiaryAccent(context)
        private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val backdrop = CapturedBackdropRenderer(this)
        private val panelClip = Path()
        private val imageRootToPanel = Matrix()
        private val tintPaint = Paint()
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ThemeSupport.text(context) }
        private val textPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconPaint.color; textSize = CaptureActions.LABEL_SIZE_SP * scaledDensity; textAlign = Paint.Align.CENTER
        }
        private val circle = ControlGlass(context, 14f * density)
        private val bar = ControlGlass(context, 28f * density)
        private val imageBounds = RectF()
        private val circleBounds = RectF(0f,0f,48f*density,48f*density)
        private val barBounds = RectF()
        private val toolbar = CaptureToolPreferences.read(context).toolbar
        private val labels = toolbar.actions.map { it.label }
        private val icons = toolbar.actions.map { action -> path(when (action) {
            CaptureAction.SMART_SCAN -> "M15.5 14h-.79l-.28-.27A6.471 6.471 0 0 0 16 9.5C16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zM9.5 14C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z"
            CaptureAction.COPY_TEXT -> "M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z"
            CaptureAction.SCAN_QR -> "M3 3h8v8H3zM5 5v4h4V5zM13 3h8v8h-8zM15 5v4h4V5zM3 13h8v8H3zM5 15v4h4v-4zM6 6h2v2H6zM16 6h2v2h-2zM6 16h2v2H6zM13 13h3v3h-3zM17 13h2v2h-2zM19 15h2v3h-2zM13 17h2v4h-2zM15 19h3v2h-3zM17 16h2v3h-2zM19 19h2v2h-2z"
            CaptureAction.TRANSLATE -> "M12.87 15.07l-2.54-2.51.03-.03A17.52 17.52 0 0 0 14.07 6H17V4h-7V2H8v2H1v1.99h11.17C11.5 7.92 10.44 9.75 9 11.35 8.07 10.32 7.3 9.19 6.69 8H4.69c.73 1.63 1.73 3.17 2.98 4.56l-5.09 5.02L4 19l5-5 3.11 3.11.76-2.04zM18.5 10h-2L12 22h2l1.12-3h4.75L21 22h2l-4.5-12zM15.88 17l1.62-4.33L19.12 17h-3.24z"
            CaptureAction.FULLSCREEN -> "M7 14H5v5h5v-2H7v-3zm-2-4h2V7h3V5H5v5zm12 7h-3v2h5v-5h-2v3zM14 5v2h3v3h2V5h-5z"
            CaptureAction.INSPECT_TEXT -> "M14 2H6c-1.1 0-2 .9-2 2v16c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V8l-6-6zm-1 6V3.5L17.5 8H13zm-.5 2a4.5 4.5 0 1 0 2.39 8.31L17.59 21 19 19.59l-2.69-2.7A4.5 4.5 0 0 0 12.5 10zm0 2a2.5 2.5 0 1 1 0 5 2.5 2.5 0 0 1 0-5z"
            CaptureAction.COPY_TABLE -> "M10 10.02h5V21h-5zM17 21h3c1.1 0 2-.9 2-2v-9h-5v11zM20 3H4c-1.1 0-2 .9-2 2v3h20V5c0-1.1-.9-2-2-2zM2 19c0 1.1.9 2 2 2h4V10H2v9z"
            CaptureAction.FORMULA -> "M18 4v3h-7.5l4 5-4 5H18v3H6v-2l5-6-5-6V4z"
        }, if (action == CaptureAction.SCAN_QR) Path.FillType.EVEN_ODD else Path.FillType.WINDING) }
        private val arrangeIcon = path("M3 17v2h6v-2H3zm0-12v2h10V5H3zm10 16v-2h8v-2h-8v-2h-2v6h2zM7 9v2H3v2h4v2h2V9H7zm14 4V9h-2v2h-8v2h8v2h2v-2h2v-2h-2zM15 9h2V3h-2v2h-2v2h2v2z")
        private val closeIcon = path("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")
        private val shareIcon = path("M18 16.08c-.76 0-1.44.3-1.96.77l-7.13-4.15a3.6 3.6 0 0 0 0-1.4l7.05-4.11A3 3 0 1 0 15 5c0 .24.03.47.09.7L8.04 9.81A3 3 0 1 0 6 15c.8 0 1.52-.31 2.04-.81l7.12 4.16c-.05.21-.08.43-.08.65A2.92 2.92 0 1 0 18 16.08z")
        private val moreIcon = Path().apply { for (y in floatArrayOf(5f,12f,19f)) addCircle(12f,y,2f,Path.Direction.CW) }
        private val background = OverlayHazeRenderer(context)
        private val enteredAt = SystemClock.uptimeMillis()
        private val effectSession = CaptureEffectSession(BitmapRepository.getCaptureStartedAt(bitmap))
            .takeIf { it.startUptimeMillis in 1L..enteredAt }
        private val optionalRipple = OverlayHazePreferences.optionalCtsRipple(context) && OverlayHazePreferences.rippleIntensity(context) > 0
        private val edgeLighting = OverlayHazePreferences.ctsEdgeLighting(context) && OverlayHazePreferences.edgeIntensity(context) > 0
        private val rippleDuration = OverlayHazePreferences.speedMillis(context)
        private val ghost = BitmapRepository.captureGhost(bitmap) ?: GhostPreferences.keepOn(context)
        // Same 24-unit outlined body/eyes as the main chat's GhostChatGlyph.
        private val ghostIcon = path("M4 21V10C4 5.6 7.6 2 12 2C16.4 2 20 5.6 20 10V21L16 18.5L12 21L8 18.5Z")
        private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            val colors = rippleColorScheme(context)
            color = (if (ghost) colors.primary else colors.onSurface).toArgb()
            strokeWidth = 1.5f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val motion = InterfaceAnimations.enabled(context) && ValueAnimator.areAnimatorsEnabled() &&
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode != true
        private var chromeWaveRadius = Float.POSITIVE_INFINITY
        private var entrance = if (motion) 0f else 1f
        private var animator: ValueAnimator? = null
        private var firstDraw = true
        private var displayLabels = labels
        private var toolbarLayout = toolbar.layout(0f)
        private var labelBaseline = 0f

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (motion) animator = ValueAnimator.ofFloat(0f,1f).apply {
                duration = if (optionalRipple && effectSession != null) maxOf(280L, rippleDuration.toLong()) else 280L
                interpolator = android.view.animation.LinearInterpolator()
                val startedAt = SystemClock.uptimeMillis()
                val slide = PathInterpolator(.4f,0f,.2f,1f)
                addUpdateListener { entrance = slide.getInterpolation(((SystemClock.uptimeMillis()-startedAt)/280f).coerceIn(0f,1f)); invalidate() }
                start()
            }
        }

        fun stopAnimation() { animator?.cancel(); animator?.removeAllUpdateListeners(); animator = null }
        fun release() { stopAnimation(); backdrop.close() }
        override fun onDetachedFromWindow() { release(); super.onDetachedFromWindow() }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            imageBounds.set(0f,0f,w.toFloat(),h.toFloat())
            tintPaint.shader = LinearGradient(0f,0f,0f,h.toFloat().coerceAtLeast(1f),
                floatArrayOf(.50f,.85f,.20f,.65f,.50f).map { alpha(ThemeSupport.mix(accent,Color.WHITE,it),.06f) }.toIntArray(),
                null,Shader.TileMode.CLAMP)
            val usableWidth = (w-insets.left-insets.right-24f*density).coerceAtLeast(1f)
            val barWidth = min(usableWidth,(OverlayBar.frameWidth(context)-24f)*density)
            val left = insets.left+(w-insets.left-insets.right-barWidth)/2f
            val bottom = h-insets.bottom-12f*density
            barBounds.set(left,bottom-CaptureActions.BAR_HEIGHT_DP*density,left+barWidth,bottom)
            toolbarLayout = toolbar.layout((barWidth / density - CaptureActions.HORIZONTAL_PADDING_DP * 2f).coerceAtLeast(0f))
            val slot = toolbarLayout.actionWidthDp * density
            displayLabels = List(labels.size) { android.text.TextUtils.ellipsize(labels[it],textPaint,
                slot,android.text.TextUtils.TruncateAt.END).toString() }
            val metrics = textPaint.fontMetrics
            labelBaseline = barBounds.top+59f*density-(metrics.ascent+metrics.descent)/2f
            background.resize(w.toFloat(),h.toFloat())
        }

        override fun onDraw(canvas: Canvas) {
            if (bitmap.isRecycled) return
            canvas.drawBitmap(bitmap,null,imageBounds,imagePaint)
            canvas.drawColor(0x0d000000)
            canvas.drawRect(imageBounds,tintPaint)
            // One absolute screen-space wave serves the haze and every control.
            val expanding = motion && optionalRipple && effectSession != null
            val progress = if (expanding) effectSession!!.progress(SystemClock.uptimeMillis(),rippleDuration) else 1f
            chromeWaveRadius = if (expanding && progress < 1f)
                OverlayHazeGeometry.radius(width.toFloat(),height.toFloat(),progress) else Float.POSITIVE_INFINITY
            background.draw(canvas,progress,showRipple=expanding,showEdges=edgeLighting)
            val top = insets.top+16f*density-160f*density*(1f-entrance)
            val right = width-insets.right-16f*density
            val save = canvas.save()
            // Slide fully rendered controls; fading their material independently
            // produces a different glass surface when the Activity takes over.
            iconPaint.alpha = 255; textPaint.alpha = 255
            drawCircle(canvas,insets.left+16f*density,top,closeIcon)
            drawGhostCircle(canvas,right-160f*density,top)
            drawCircle(canvas,right-104f*density,top,shareIcon)
            drawCircle(canvas,right-48f*density,top,moreIcon)
            val bottomSlide = 160f*density*(1f-entrance)
            canvas.translate(0f,bottomSlide)
            if (toolbar.visible) {
            drawPanelBackdrop(canvas,barBounds,28f*density,0f,bottomSlide)
            bar.draw(canvas,barBounds,width*.5f,height*.5f-bottomSlide,chromeWaveRadius)
            val slot = toolbarLayout.actionWidthDp * density
            val actionsLeft = barBounds.left + CaptureActions.HORIZONTAL_PADDING_DP * density
            val actionSave = canvas.save()
            canvas.clipRect(actionsLeft,barBounds.top,actionsLeft+toolbarLayout.actionViewportDp*density,barBounds.bottom)
            for (i in labels.indices) {
                val center = actionsLeft+slot*(i+.5f)
                drawIcon(canvas,icons[i],center-12f*density,barBounds.top+19f*density,24f*density)
                canvas.drawText(displayLabels[i],center,labelBaseline,textPaint)
            }
            canvas.restoreToCount(actionSave)
            if (toolbar.showArrange) drawIcon(canvas,arrangeIcon,
                actionsLeft+(toolbarLayout.actionViewportDp+toolbarLayout.arrangeWidthDp*.5f)*density-12f*density,
                barBounds.centerY()-12f*density,24f*density)

            }
            canvas.restoreToCount(save)
            if (BuildConfig.DEBUG && firstDraw) {
                firstDraw = false
                val now = SystemClock.uptimeMillis()
                android.util.Log.i("RippleAccess", "Held preview first draw: gate_down_ms=${now-downAt}, screenshot_ready_ms=${now-readyAt}, renderer=native")
            }
        }

        private fun drawGhostCircle(canvas: Canvas, left: Float, top: Float) {
            val save = canvas.save(); canvas.translate(left,top)
            drawPanelBackdrop(canvas,circleBounds,14f*density,left,top)
            circle.draw(canvas,circleBounds,width*.5f-left,height*.5f-top,chromeWaveRadius)
            canvas.translate(11f*density,11f*density); canvas.scale(26f/24f*density,26f/24f*density)
            ghostPaint.style = Paint.Style.FILL; ghostPaint.alpha = 31
            canvas.drawPath(ghostIcon,ghostPaint)
            ghostPaint.style = Paint.Style.STROKE; ghostPaint.alpha = 255
            canvas.drawPath(ghostIcon,ghostPaint)
            ghostPaint.style = Paint.Style.FILL
            canvas.drawCircle(9f,10.5f,1.2f,ghostPaint)
            canvas.drawCircle(15f,10.5f,1.2f,ghostPaint)
            canvas.restoreToCount(save)
        }

        private fun drawCircle(canvas: Canvas, left: Float, top: Float, icon: Path) {
            val save = canvas.save(); canvas.translate(left,top)
            drawPanelBackdrop(canvas,circleBounds,14f*density,left,top)
            circle.draw(canvas,circleBounds,width*.5f-left,height*.5f-top,chromeWaveRadius)
            drawIcon(canvas,icon,11f*density,11f*density,26f*density)
            canvas.restoreToCount(save)
        }

        private fun drawPanelBackdrop(canvas: Canvas, bounds: RectF, radius: Float, offsetX: Float, offsetY: Float) {
            val corner = if (theme == ThemeStyle.MINERAL) min(radius,16f*density) else radius
            panelClip.rewind(); panelClip.addRoundRect(bounds,corner,corner,Path.Direction.CW)
            imageRootToPanel.setTranslate(-offsetX,-offsetY)
            backdrop.drawPanel(canvas,bitmap,imageBounds,panelClip,imageRootToPanel)
        }

        private fun drawIcon(canvas: Canvas, icon: Path, x: Float, y: Float, size: Float) {
            val save = canvas.save(); canvas.translate(x,y); canvas.scale(size/24f,size/24f)
            canvas.drawPath(icon,iconPaint); canvas.restoreToCount(save)
        }
    }

    /** The same material is drawn by Compose after the held-preview handover. */
    private class ControlGlass(context: Context, radius: Float) {
        private val material = CaptureChromeDrawable(context, radius)
        fun draw(canvas: Canvas, bounds: RectF, waveCenterX: Float = 0f, waveCenterY: Float = 0f,
            waveRadius: Float = Float.POSITIVE_INFINITY) {
            material.setBounds(0,0,bounds.width().toInt(),bounds.height().toInt())
            val save = canvas.save(); canvas.translate(bounds.left,bounds.top)
            material.draw(canvas,waveCenterX-bounds.left,waveCenterY-bounds.top,waveRadius)
            canvas.restoreToCount(save)
        }
    }
    companion object {
        private fun alpha(color:Int,opacity:Float)=(color and 0xffffff) or ((opacity.coerceIn(0f,1f)*255f).toInt() shl 24)
        private fun path(data:String,fill:Path.FillType=Path.FillType.WINDING)=PathParser.createPathFromPathData(data)!!.apply{fillType=fill}
    }
}

