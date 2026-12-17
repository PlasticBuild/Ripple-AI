package com.plasticbuild.ripple

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout

/** Keeps the same child controls; only a committed vertical swipe moves the dock. */
class CaptureToolbarSwipeLayout(context: Context, private val position: CaptureToolbarPosition) : FrameLayout(context) {
    private val swipe = CaptureDockSwipeGesture(ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        48f * resources.displayMetrics.density)
    // A control drawn by a sibling underneath this dock needs its whole gesture.
    internal var passThroughDown: ((MotionEvent) -> Boolean)? = null
    private var childrenCancelled = false
    /** Displayed edge, independent of the immediately committed docking preference. */
    internal var dockFraction = if (position.atTop) 1f else 0f
        private set
    private val dockFrames = LinkedHashSet<Runnable>()
    internal fun displayDockFraction(value: Float) {
        dockFraction = value.coerceIn(0f, 1f)
        dockFrames.toList().forEach(Runnable::run)
    }
    fun observeDockFrames(observer: Runnable): java.io.Closeable {
        dockFrames.add(observer)
        return java.io.Closeable { dockFrames.remove(observer) }
    }
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Capture controls"
        CaptureToolbarDock.accessibilityMove(this, position)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (passThroughDown?.invoke(event) == true) return false
            swipe.begin(event.rawX, event.rawY)
            childrenCancelled = false
        }
        if (event.pointerCount > 1) swipe.block()
        if (event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_UP)
            swipe.move(event.rawX, event.rawY)
        if (swipe.consumed) {
            if (!childrenCancelled) {
                // Cancel the child that accepted DOWN even if a scroll view disallowed interception.
                val cancel = MotionEvent.obtain(event)
                try { cancel.action = MotionEvent.ACTION_CANCEL; super.dispatchTouchEvent(cancel) }
                finally { cancel.recycle() }
                childrenCancelled = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                swipe.finish()?.let { top ->
                    if (position.atTop != top) FeedbackHaptics.onToolbarPress(context)
                    position.dock(top)
                }
                parent?.requestDisallowInterceptTouchEvent(false)
            } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                swipe.cancel(); parent?.requestDisallowInterceptTouchEvent(false)
            }
            return true
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swipe.cancel()
        // Blank padding is also a valid swipe start; unclaimed events still reach children.
        return handled || event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        swipe.block() // A fold/resize cannot finish a swipe using stale coordinates.
        super.onSizeChanged(w, h, oldw, oldh)
    }
    override fun onDetachedFromWindow() { swipe.cancel(); super.onDetachedFromWindow() }
}
