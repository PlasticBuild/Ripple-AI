package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Insets
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager

/** Keep default activation windows above navigation buttons and the bottom system-gesture area,
 * without changing saved geometry. A per-overlay opt-in retains the configured navigation overlap;
 * physical-button quick taps continue to use their separate native routing geometry.
 */
internal class ActivationNavigationInsets(private val changed: () -> Unit) {
    private var context: Context? = null
    private var manager: WindowManager? = null
    private var observer: View? = null
    private var reserved = Insets.NONE

    fun bind(context: Context, manager: WindowManager?) {
        if (manager == null) return
        if (this.context !== context || this.manager !== manager) {
            close()
            this.context = context
            this.manager = manager
            // This window observes full-display insets even on Android 10. Insets
            // dispatched to a small activation window are clipped to that window,
            // and disappear when its hit area has already moved above the buttons.
            // The observer has no drawing, focus or touch handling.
            val view = View(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setWillNotDraw(true)
            }
            view.setOnApplyWindowInsetsListener { _, insets ->
                update(activationInsets(insets))
                insets
            }
            val params = WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                title = "Ripple navigation inset observer"
                if (Build.VERSION.SDK_INT >= 30) {
                    setFitInsetsTypes(0)
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (runCatching { manager.addView(view, params) }.isSuccess) {
                observer = view
                view.requestApplyInsets()
            }
        }
        // Obtain current full-display insets before making a newly attached hit
        // area touchable. The observer then follows navigation-mode/bar changes.
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            update(activationInsets(manager.maximumWindowMetrics.windowInsets))
        }
    }

    fun fit(params: WindowManager.LayoutParams, coverNavigationButtons: Boolean = false) {
        val context = context ?: return
        val metrics = ActivationDisplays.currentMetrics(context)
        avoidButtons(params, metrics.widthPixels, metrics.heightPixels, reserved, coverNavigationButtons)
    }

    private fun update(next: Insets) {
        if (next == reserved) return
        reserved = next
        changed()
    }

    fun close() {
        observer?.let { view ->
            view.setOnApplyWindowInsetsListener(null)
            runCatching { manager?.removeViewImmediate(view) }
        }
        observer = null
        manager = null
        context = null
        reserved = Insets.NONE
    }

    companion object {
        /** Gesture navigation has no tappable-element inset, but its input monitor
         * can still intercept the lower part of an otherwise attached overlay.
         * Move the full runtime target above that band instead of clipping it.
         * Keep [buttonInsets] separate: native button routing must not treat a
         * gesture strip, status bar or IME as a physical navigation button. */
        internal fun activationInsets(insets: WindowInsets): Insets {
            val buttons = buttonInsets(insets)
            val bottom = if (Build.VERSION.SDK_INT >= 30) maxOf(
                insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom,
                insets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom)
            else {
                @Suppress("DEPRECATION")
                // systemWindowInsetBottom can include the IME on Android 10.
                // The stable bottom and mandatory gesture band do not follow it.
                maxOf(insets.stableInsetBottom, insets.mandatorySystemGestureInsets.bottom)
            }
            return Insets.of(buttons.left, buttons.top, buttons.right, maxOf(buttons.bottom, bottom))
        }

        internal fun buttonInsets(insets: WindowInsets): Insets {
            val navigation: Insets
            val tappable: Insets
            if (Build.VERSION.SDK_INT >= 30) {
                navigation = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                tappable = insets.getInsetsIgnoringVisibility(WindowInsets.Type.tappableElement())
            } else {
                @Suppress("DEPRECATION")
                navigation = Insets.of(insets.systemWindowInsetLeft, 0,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                tappable = insets.tappableElementInsets
            }
            return intersection(navigation, tappable)
        }

        internal fun intersection(navigation: Insets, tappable: Insets): Insets = Insets.of(
            minOf(navigation.left, tappable.left).coerceAtLeast(0),
            minOf(navigation.top, tappable.top).coerceAtLeast(0),
            minOf(navigation.right, tappable.right).coerceAtLeast(0),
            minOf(navigation.bottom, tappable.bottom).coerceAtLeast(0))

        internal fun avoidButtons(params: WindowManager.LayoutParams, width: Int, height: Int, buttons: Insets,
            coverNavigationButtons: Boolean = false) {
            if (coverNavigationButtons || buttons == Insets.NONE || width <= 0 || height <= 0) return
            val left = buttons.left.coerceIn(0, width - 1)
            val top = buttons.top.coerceIn(0, height - 1)
            val right = (width - buttons.right).coerceIn(left + 1, width)
            val bottom = (height - buttons.bottom).coerceIn(top + 1, height)
            // Keep the full configured target wherever it fits. Only an oversized
            // custom target is reduced to the available area beside the buttons.
            params.width = params.width.coerceIn(1, right - left)
            params.height = params.height.coerceIn(1, bottom - top)
            params.x = params.x.coerceIn(left, right - params.width)
            params.y = params.y.coerceIn(top, bottom - params.height)
        }
    }
}
