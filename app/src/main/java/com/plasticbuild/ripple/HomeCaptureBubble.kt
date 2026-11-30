package com.plasticbuild.ripple

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/** One service-owned window, never persisted and never a permanent activation setting. */
internal class HomeCaptureBubble(
    val ticket: ScreenSelectionTicket,
    private val context: () -> Context,
    private val manager: () -> WindowManager?,
    private val capture: () -> Unit,
    private val cancel: () -> Unit
) {
    private var window: View? = null
    private var owner: WindowManager? = null
    private var position: WindowManager.LayoutParams? = null
    private var previousArea: Rect? = null
    private var hidden = false
    private var closed = false

    fun show(): Boolean = !closed && !hidden && runCatching { bind() }
        .onFailure { android.util.Log.w("HomeCaptureBubble", "Could not prepare the temporary capture control", it) }.getOrDefault(false)
    fun rebind() { if (!closed && !hidden && !show()) cancel() }
    fun hideBeforeCapture() { hidden = true; removeWindow() }
    fun close() { closed = true; removeWindow() }
    private fun removeWindow() {
        window?.let { view -> runCatching { owner?.removeViewImmediate(view) } }
        window = null; owner = null
    }
    @SuppressLint("ClickableViewAccessibility")
    private fun bind(): Boolean {
        val ctx = context(); val wm = manager() ?: return false
        val old = position
        val area = HomeCaptureArea.usable(wm)
        val density = ctx.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val width = minOf(dp(184), area.width()).coerceAtLeast(1)
        val height = minOf(dp(56), area.height()).coerceAtLeast(1)
        val point = if (old != null && previousArea != null)
            HomeCapturePosition.reposition(old.x, old.y, old.width, old.height, previousArea!!, width, height, area)
        else HomeCapturePosition.clamp(area.right-width-dp(12), area.top+area.height()/2, width, height, area)
        removeWindow()
        val params = WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.LEFT; x = point.first; y = point.second }
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = CaptureChromeDrawable(ctx, 28f * density)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val shutter = Button(ctx).apply {
            text = "Capture"; isAllCaps = false; textSize = 16f
            setTextColor(ThemeSupport.text(ctx)); background = null; setPadding(dp(6), 0, dp(6), 0)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            contentDescription = "Capture screen. Drag to move."
            setOnClickListener { capture() }
        }
        panel.addView(shutter, LinearLayout.LayoutParams(0, -1, 1f))
        panel.addView(CloseButton(ctx, Runnable { cancel() }).apply { contentDescription = "Cancel screen capture" },
            LinearLayout.LayoutParams(dp(44), -1))
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var startX = 0f; var startY = 0f; var originX = 0; var originY = 0; var dragged = false
        shutter.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX=event.rawX; startY=event.rawY; originX=params.x; originY=params.y; dragged=false }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX-startX)>slop || abs(event.rawY-startY)>slop) dragged=true
                    if (dragged && window === panel) {
                        val next = HomeCapturePosition.clamp(originX+(event.rawX-startX).roundToInt(), originY+(event.rawY-startY).roundToInt(), width, height, area)
                        params.x=next.first; params.y=next.second
                        runCatching { wm.updateViewLayout(panel, params) }
                    }
                }
                MotionEvent.ACTION_UP -> { if (!dragged) view.performClick(); dragged=false }
                MotionEvent.ACTION_CANCEL -> dragged=false
            }
            true
        }
        return try {
            wm.addView(panel, params); window=panel; owner=wm; position=params; previousArea=area; true
        } catch (error: RuntimeException) {
            android.util.Log.w("HomeCaptureBubble", "Could not attach the temporary capture control", error)
            false
        }
    }
}

internal object HomeCaptureArea {
    @Suppress("DEPRECATION")
    fun usable(wm: WindowManager): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.currentWindowMetrics
            val bounds = Rect(metrics.bounds)
            val safe = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return Rect(bounds.left+safe.left, bounds.top+safe.top, bounds.right-safe.right, bounds.bottom-safe.bottom)
                .takeIf { it.width()>0 && it.height()>0 } ?: bounds
        }
        // API 29 has no WindowMetrics. Real display pixels preserve the same
        // absolute coordinate space as FLAG_LAYOUT_IN_SCREEN; no guessed bar offset.
        val display = wm.defaultDisplay
        val metrics = DisplayMetrics().also(display::getRealMetrics)
        val bounds = Rect(0, 0, metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
        val cutout = display.cutout ?: return bounds
        return Rect(cutout.safeInsetLeft, cutout.safeInsetTop, bounds.right-cutout.safeInsetRight, bounds.bottom-cutout.safeInsetBottom)
            .takeIf { it.width()>0 && it.height()>0 } ?: bounds
    }
}

internal object HomeCapturePosition {
    fun clamp(x: Int, y: Int, width: Int, height: Int, area: Rect): Pair<Int, Int> =
        x.coerceIn(area.left, maxOf(area.left, area.right-width)) to y.coerceIn(area.top, maxOf(area.top, area.bottom-height))
    fun reposition(x: Int, y: Int, oldWidth: Int, oldHeight: Int, oldArea: Rect, width: Int, height: Int, area: Rect): Pair<Int, Int> {
        val fractionX = ((x-oldArea.left).toFloat() / (oldArea.width()-oldWidth).coerceAtLeast(1)).coerceIn(0f,1f)
        val fractionY = ((y-oldArea.top).toFloat() / (oldArea.height()-oldHeight).coerceAtLeast(1)).coerceIn(0f,1f)
        return clamp(area.left+((area.width()-width).coerceAtLeast(0)*fractionX).roundToInt(),
            area.top+((area.height()-height).coerceAtLeast(0)*fractionY).roundToInt(), width, height, area)
    }
}
