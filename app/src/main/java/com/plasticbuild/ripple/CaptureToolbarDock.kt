package com.plasticbuild.ripple

import android.graphics.Rect
import android.animation.ValueAnimator
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.view.animation.PathInterpolator
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.graphics.Insets
import java.io.Closeable
import kotlin.math.max
import kotlin.math.roundToInt

/** Repositions the existing native toolbar, so text focus and tool state survive. */
object CaptureToolbarDock {
    internal const val MOVE_DURATION_MS = 220L
    internal fun motionAllowed(context: Context): Boolean = InterfaceAnimations.enabled(context) &&
        ValueAnimator.areAnimatorsEnabled() &&
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f &&
        context.getSystemService(PowerManager::class.java)?.isPowerSaveMode != true

    internal fun interpolate(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction.coerceIn(0f, 1f)

    internal data class Margins(val left: Int, val top: Int, val right: Int, val bottom: Int)

    internal fun margins(density: Float, left: Int, top: Int, right: Int, bottom: Int, ime: Int, atTop: Boolean = false,
        headerAtTop: Boolean = true): Margins {
        fun dp(value: Int) = (value * density).roundToInt()
        // The 48 dp Close/Find row keeps its 16 dp edge margin and 12 dp gap at either edge.
        return Margins(left + dp(12), top + dp(if (headerAtTop) 76 else 12), right + dp(12),
            (if (atTop) bottom else max(bottom, ime)) + dp(if (headerAtTop) 12 else 76))
    }

    @JvmStatic fun selectionViewportWidth(view: View): Int {
        val safe = ViewCompat.getRootWindowInsets(view)?.getInsetsIgnoringVisibility(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())?.let { localInsets(view, it) } ?: Insets.NONE
        return (view.width - safe.left - safe.right - (16 * view.resources.displayMetrics.density).roundToInt()).coerceAtLeast(1)
    }

    /** Insets are window-relative; nested/folded view origins must not apply them twice. */
    internal fun relativeInsets(left: Int, top: Int, width: Int, height: Int, rootLeft: Int, rootTop: Int,
        rootWidth: Int, rootHeight: Int, insets: Insets): Insets = Insets.of(
        max(0, rootLeft + insets.left - left), max(0, rootTop + insets.top - top),
        max(0, left + width - (rootLeft + rootWidth - insets.right)),
        max(0, top + height - (rootTop + rootHeight - insets.bottom)))

    private fun localInsets(view: View, insets: Insets): Insets {
        val origin = IntArray(2); val rootOrigin = IntArray(2)
        view.getLocationInWindow(origin); view.rootView.getLocationInWindow(rootOrigin)
        return relativeInsets(origin[0], origin[1], view.width, view.height, rootOrigin[0], rootOrigin[1],
            view.rootView.width, view.rootView.height, insets)
    }

    internal fun selectionBounds(width: Int, height: Int, dockTop: Int, dockBottom: Int, atTop: Boolean,
        safe: Insets, popupWidth: Int, popupHeight: Int, gap: Int): Rect {
        return selectionBounds(width, height, dockTop, dockBottom, if (atTop) 1f else 0f,
            safe, popupWidth, popupHeight, gap)
    }

    internal fun selectionBounds(width: Int, height: Int, dockTop: Int, dockBottom: Int, fraction: Float,
        safe: Insets, popupWidth: Int, popupHeight: Int, gap: Int): Rect {
        val left = ((width - popupWidth) / 2).coerceIn(safe.left + gap,
            max(safe.left + gap, width - safe.right - gap - popupWidth))
        val preferred = interpolate((dockTop - popupHeight - gap).toFloat(), (dockBottom + gap).toFloat(), fraction).roundToInt()
        val top = preferred.coerceIn(safe.top + gap, max(safe.top + gap, height - safe.bottom - gap - popupHeight))
        return Rect(left, top, left + popupWidth, top + popupHeight)
    }

    /** Selection controls dock beside the toolbar; the returned box is view-local. */
    @JvmStatic fun selectionBounds(view: View, toolbar: View?, position: CaptureToolbarPosition,
        popupWidth: Int, popupHeight: Int): Rect {
        val insets = ViewCompat.getRootWindowInsets(view)
        val system = insets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()) ?: Insets.NONE
        val ime = insets?.getInsets(WindowInsetsCompat.Type.ime()) ?: Insets.NONE
        val safe = localInsets(view, Insets.of(system.left, system.top, system.right, max(system.bottom, ime.bottom)))
        val origin = IntArray(2); val dockOrigin = IntArray(2)
        view.getLocationInWindow(origin); toolbar?.getLocationInWindow(dockOrigin)
        val top = if (toolbar != null) dockOrigin[1] - origin[1] else if (position.atTop) safe.top else view.height - safe.bottom
        val bottom = if (toolbar != null) top + toolbar.height else top
        val fraction = (toolbar as? CaptureToolbarSwipeLayout)?.dockFraction ?: if (position.atTop) 1f else 0f
        return selectionBounds(view.width, view.height, top, bottom, fraction,
            safe, popupWidth, popupHeight, (8 * view.resources.displayMetrics.density).roundToInt())
    }

    /** No visible move control: touch users swipe; accessibility users choose this action. */
    @JvmStatic fun accessibilityMove(view: View, position: CaptureToolbarPosition) {
        var actionId = -1
        fun refresh() {
            if (actionId != -1) ViewCompat.removeAccessibilityAction(view, actionId)
            actionId = ViewCompat.addAccessibilityAction(view, position.moveLabel) { _, _ ->
                FeedbackHaptics.onToolbarPress(view.context)
                position.toggle()
                true
            }
        }
        var observation: Closeable? = null
        fun attach() { observation?.close(); observation = position.observe(Runnable { refresh() }) }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { attach() }
            override fun onViewDetachedFromWindow(v: View) { observation?.close(); observation = null }
        })
        refresh()
        if (view.isAttachedToWindow) attach()
    }

    @JvmStatic fun attach(root: FrameLayout, toolbar: CaptureToolbarSwipeLayout, position: CaptureToolbarPosition) =
        attachPair(root, toolbar, position, null, null)

    /** One inset owner coordinates both independently movable rows and their reserved edge. */
    @JvmStatic fun attachPair(root: FrameLayout, toolbar: CaptureToolbarSwipeLayout, position: CaptureToolbarPosition,
        header: CaptureToolbarSwipeLayout?, headerPosition: CaptureToolbarPosition?) {
        val density = root.resources.displayMetrics.density
        var insets: WindowInsetsCompat? = ViewCompat.getRootWindowInsets(root)
        class Dock(val view: CaptureToolbarSwipeLayout, val edge: CaptureToolbarPosition, val isHeader: Boolean) {
        var animator: ValueAnimator? = null
        var pendingStartY: Float? = null
        var startFraction = view.dockFraction
        fun finishMotion() {
            animator?.cancel(); animator = null; pendingStartY = null
            view.translationY = 0f
            view.displayDockFraction(if (edge.atTop) 1f else 0f)
        }
        fun update(animate: Boolean) {
            val safe = insets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())?.let { localInsets(root, it) }
            val fallbackTop = (ThemeSupport.controlTop(root.context) - 16 * density).roundToInt().coerceAtLeast(0)
            val navigationId = root.resources.getIdentifier("navigation_bar_height", "dimen", "android")
            val fallbackBottom = if (navigationId == 0) 0 else root.resources.getDimensionPixelSize(navigationId)
            val ime = insets?.getInsets(WindowInsetsCompat.Type.ime())?.let { localInsets(root, it).bottom } ?: 0
            val m = if (isHeader) {
                val margin = (16 * density).roundToInt()
                Margins((safe?.left ?: 0) + margin, (safe?.top ?: fallbackTop) + margin,
                    (safe?.right ?: 0) + margin, (if (edge.atTop) safe?.bottom ?: fallbackBottom else max(safe?.bottom ?: fallbackBottom, ime)) + margin)
            } else margins(density, safe?.left ?: 0, safe?.top ?: fallbackTop, safe?.right ?: 0,
                safe?.bottom ?: fallbackBottom, ime, edge.atTop, headerPosition?.atTop ?: true)
            val p = view.layoutParams as FrameLayout.LayoutParams
            val gravity = (if (edge.atTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            if (p.gravity != gravity || p.leftMargin != m.left || p.topMargin != m.top || p.rightMargin != m.right || p.bottomMargin != m.bottom) {
                val visualY = view.y
                animator?.cancel(); animator = null
                startFraction = view.dockFraction
                pendingStartY = if (animate && view.isLaidOut && view.isAttachedToWindow && motionAllowed(root.context)) visualY else null
                if (pendingStartY == null) finishMotion()
                p.gravity = gravity; p.setMargins(m.left, m.top, m.right, m.bottom); view.layoutParams = p
            }
        }
        init { view.addOnLayoutChangeListener { _, _, _, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val startY = pendingStartY
            if (startY != null) {
                pendingStartY = null
                val offset = startY - view.top
                val targetFraction = if (edge.atTop) 1f else 0f
                val fromFraction = startFraction
                view.translationY = offset
                view.displayDockFraction(fromFraction)
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = MOVE_DURATION_MS
                    interpolator = PathInterpolator(.4f, 0f, .2f, 1f)
                    addUpdateListener { value ->
                        if (!motionAllowed(root.context) || !root.isShown || root.windowVisibility != View.VISIBLE) {
                            finishMotion(); return@addUpdateListener
                        }
                        val fraction = value.animatedValue as Float
                        view.translationY = offset * (1f - fraction)
                        view.displayDockFraction(interpolate(fromFraction, targetFraction, fraction))
                    }
                    start()
                }
            } else if (right - view.left != oldRight - oldLeft || bottom - view.top != oldBottom - oldTop) {
                finishMotion() // New content height/fold cannot retain an obsolete translation.
            }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { finishMotion() }
        }) }
        }
        val docks = listOfNotNull(Dock(toolbar, position, false),
            if (header != null && headerPosition != null) Dock(header, headerPosition, true) else null)
        fun update(animate: Boolean) { docks.forEach { it.update(animate) } }
        fun finishMotion() { docks.forEach { it.finishMotion() } }
        root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (l != oldL || t != oldT || r != oldR || b != oldB) finishMotion()
            update(false)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, value ->
            if (insets != value) finishMotion()
            insets = value; update(false); value
        }
        val observations = mutableListOf<Closeable>()
        fun detach() { observations.forEach { it.close() }; observations.clear() }
        fun attach() {
            detach()
            docks.forEach { dock -> observations.add(dock.edge.observe(Runnable { update(true) })) }
            ViewCompat.requestApplyInsets(root)
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { attach() }
            override fun onViewDetachedFromWindow(view: View) { detach(); finishMotion() }
        })
        update(false)
        if (root.isAttachedToWindow) attach()
    }
}
