package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.WindowManager
import kotlin.math.roundToInt

/** Show the effective activation geometry without turning its preview into a hit area. */
internal class ActivationAreaPreviews {
    private var context: Context? = null
    private var manager: WindowManager? = null
    private val views = mutableListOf<View>()

    fun begin(context: Context, manager: WindowManager?) {
        if (this.context !== context || this.manager !== manager) {
            close()
            this.context = context
            this.manager = manager
        }
    }

    /** Returns false when the requested guide is not mounted so the caller can recover it. */
    fun show(index: Int, geometry: WindowManager.LayoutParams, accent: Int, selected: Boolean): Boolean {
        val context = context ?: return false
        val manager = manager ?: return false
        if (index < 0 || index > views.size) return false
        val params = WindowManager.LayoutParams().apply {
            copyFrom(geometry)
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            title = "Ripple activation area preview ${index + 1}"
        }
        val existing = views.getOrNull(index)
        val view = existing ?: View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        view.background = GradientDrawable().apply {
            setColor(Color.argb(65, Color.red(accent), Color.green(accent), Color.blue(accent)))
            if (selected) setStroke((2 * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1), accent)
        }
        if (existing == null) {
            if (runCatching { manager.addView(view, params) }.isSuccess) {
                views.add(view)
                return true
            }
            runCatching { manager.removeViewImmediate(view) }
            return false
        }
        if (runCatching { manager.updateViewLayout(view, params) }.isFailure) {
            trim(index)
            return false
        }
        return true
    }

    fun trim(count: Int) {
        while (views.size > count.coerceAtLeast(0)) {
            val view = views.removeAt(views.lastIndex)
            runCatching { manager?.removeViewImmediate(view) }
        }
    }

    fun close() {
        trim(0)
        manager = null
        context = null
    }
}
