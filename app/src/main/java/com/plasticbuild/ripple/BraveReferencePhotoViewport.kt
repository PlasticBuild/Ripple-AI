package com.plasticbuild.ripple

import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat

/** The hidden retained-photo page fits the actual remaining window, independently of its IME-sized
 * parent. Manual/paused inspection keeps the parent size and real insets. Only hidden-page IME
 * dispatch is isolated here; input/page ownership and the existing request deadline stay unchanged. */
internal class BraveReferencePhotoViewport(context: Context, val page: View,
    initialAutomatic: Boolean = false) : ViewGroup(context) {
    private var windowWidth = 0
    private var windowHeight = 0
    private var automatic = initialAutomatic
    private val location = IntArray(2)
    private var observedTree: ViewTreeObserver? = null
    // An ancestor can move or animate without changing this container's local bounds. Update only
    // our current child before drawing; no outgoing container can measure a reparented page.
    private val positionObserver = ViewTreeObserver.OnPreDrawListener {
        if (automatic && isAttachedToWindow && page.parent === this) layoutPage(width, height)
        true
    }

    init { clipChildren = true; clipToPadding = true; addView(page) }

    fun updateViewport(width: Int, height: Int, automatic: Boolean) {
        if (windowWidth == width && windowHeight == height && this.automatic == automatic) return
        val modeChanged = this.automatic != automatic
        windowWidth = width; windowHeight = height; this.automatic = automatic
        requestLayout()
        if (modeChanged) requestApplyInsets()
    }

    /** This UI-owned parent dispatches to its current child only; no listener/closure is installed
     * on the retained application-context WebView. Circle capture forwards the real IME whereas
     * the main composer already consumes it. Keep this hidden automation page independent of both.
     * Zero and forward instead of consuming: state changes must reach WebView to reset its viewport.
     * Manual/paused pages receive the original object and their normal visible-parent dimensions. */
    override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
        // Typed IME insets and Chromium's modern IME mapping begin at Android R. Core's API29
        // builder cannot serialize its IME override into native WindowInsets; preserve that legacy
        // packet exactly instead of accidentally rewriting system/navigation bars.
        val delivered = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && automatic && page.parent === this) {
            WindowInsetsCompat.Builder(WindowInsetsCompat.toWindowInsetsCompat(insets, this))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                .setVisible(WindowInsetsCompat.Type.ime(), false)
                .build().toWindowInsets() ?: insets
        } else insets
        return super.dispatchApplyWindowInsets(delivered)
    }

    private fun pageSize(parentWidth: Int, parentHeight: Int, placed: Boolean): Pair<Int, Int> {
        if (!automatic || windowWidth <= 0 || windowHeight <= 0 || parentWidth <= 0 ||
            parentHeight <= 0 || !isAttachedToWindow || !placed) return parentWidth to parentHeight
        getLocationInWindow(location)
        val top = location[1]
        if (top < 0 || top >= windowHeight) return parentWidth to parentHeight
        // A full window height at a positive pane origin extends below the window. Chromium then
        // clips visualViewport independently, making CSS-to-native touch scaling non-uniform.
        val remaining = (windowHeight.toLong() - top.toLong()).coerceIn(1L, 4096L).toInt()
        return minOf(parentWidth, windowWidth, 2048) to remaining
    }

    private fun measurePage(parentWidth: Int, parentHeight: Int, placed: Boolean) {
        if (page.parent !== this) return
        val (width, height) = pageSize(parentWidth, parentHeight, placed)
        if (page.measuredWidth != width || page.measuredHeight != height || page.isLayoutRequested) {
            page.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        measurePage(width, height, placed = isLaidOut)
    }

    private fun layoutPage(parentWidth: Int, parentHeight: Int) {
        if (page.parent !== this) return
        // onLayout has the new parent placement; onMeasure can still see its previous position.
        measurePage(parentWidth, parentHeight, placed = true)
        if (page.parent === this) page.layout(0, 0, page.measuredWidth, page.measuredHeight)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        layoutPage(right - left, bottom - top)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        observedTree = viewTreeObserver.also { it.addOnPreDrawListener(positionObserver) }
        requestApplyInsets()
    }

    override fun onDetachedFromWindow() {
        observedTree?.takeIf { it.isAlive }?.removeOnPreDrawListener(positionObserver)
        observedTree = null
        super.onDetachedFromWindow()
    }
}
