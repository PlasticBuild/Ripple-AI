package com.plasticbuild.ripple

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.util.function.Consumer

/** Real cross-window background blur. Never applies a RenderEffect to text or reads screen pixels. */
internal class WindowBackdropBlur private constructor(private val window: Window) :
    View.OnAttachStateChangeListener, ViewTreeObserver.OnWindowFocusChangeListener, AutoCloseable {
    private val decor = window.decorView
    private val app = window.context.applicationContext
    private val manager = window.context.getSystemService(WindowManager::class.java)
    private var attached = false
    private var closed = false
    private var listening = false
    private var available = false
    private var leases = 0
    private var managedExternally = false
    private var focusTree: ViewTreeObserver? = null
    private val refreshTask = Runnable { refresh() }
    private val appearance = AppearanceObserver.observe(decor, Runnable { schedule() })
    private val blurChanged = Consumer<Boolean> { available = it; refresh() }
    private val powerChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = refresh()
    }

    companion object {
        @JvmStatic fun release(window: Window) {
            (window.decorView.getTag(R.id.window_backdrop_blur) as? WindowBackdropBlur)?.close()
            // Also clear a radius installed before attachment or by an earlier capture binding.
            if (Build.VERSION.SDK_INT >= 31) try { window.setBackgroundBlurRadius(0) } catch (_: RuntimeException) { }
        }
        @JvmStatic fun install(window: Window): WindowBackdropBlur {
            return binding(window).also { it.managedExternally = true }
        }
        /** Compose content shares its actual dialog binding until its final lease closes. */
        @JvmStatic fun acquire(window: Window): AutoCloseable {
            val owner = binding(window)
            owner.leases++
            var released = false
            return AutoCloseable {
                if (!released) {
                    released = true
                    owner.leases--
                    if (owner.leases == 0 && !owner.managedExternally) owner.close()
                }
            }
        }
        private fun binding(window: Window): WindowBackdropBlur {
            val existing = window.decorView.getTag(R.id.window_backdrop_blur) as? WindowBackdropBlur
            if (existing != null && !existing.closed) return existing
            return WindowBackdropBlur(window).also {
                window.decorView.setTag(R.id.window_backdrop_blur, it)
                it.decor.addOnAttachStateChangeListener(it)
                if (it.decor.isAttachedToWindow) it.onViewAttachedToWindow(it.decor)
            }
        }
    }

    private fun schedule() {
        if (!attached || closed) return
        decor.removeCallbacks(refreshTask)
        decor.post(refreshTask)
    }

    private fun refresh() {
        if (closed || Build.VERSION.SDK_INT < 31) return
        val eligible = attached && decor.isShown && decor.windowVisibility == View.VISIBLE && decor.hasWindowFocus()
        val radius = BackdropBlurPolicy.windowRadiusPx(AppearancePreferences.blurDp(app),
            decor.resources.displayMetrics.density, eligible, available,
            app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true, Build.VERSION.SDK_INT)
        try { window.setBackgroundBlurRadius(radius) } catch (_: RuntimeException) { available = false }
    }

    override fun onViewAttachedToWindow(view: View) {
        if (attached || closed) return
        attached = true
        focusTree = decor.viewTreeObserver.also { it.addOnWindowFocusChangeListener(this) }
        ContextCompat.registerReceiver(app, powerChanged, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                manager?.addCrossWindowBlurEnabledListener(app.mainExecutor, blurChanged)
                listening = manager != null
                available = manager?.isCrossWindowBlurEnabled == true
            } catch (_: RuntimeException) { available = false }
        }
        refresh()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) = refresh()
    override fun onViewDetachedFromWindow(view: View) {
        if (!attached) return
        attached = false
        decor.removeCallbacks(refreshTask)
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(this)
        focusTree = null
        app.unregisterReceiver(powerChanged)
        if (Build.VERSION.SDK_INT >= 31 && listening) {
            listening = false
            try { manager?.removeCrossWindowBlurEnabledListener(blurChanged) } catch (_: RuntimeException) { }
        }
        refresh()
    }

    override fun close() {
        if (closed) return
        onViewDetachedFromWindow(decor)
        closed = true
        appearance.close()
        decor.removeOnAttachStateChangeListener(this)
        if (decor.getTag(R.id.window_backdrop_blur) === this) decor.setTag(R.id.window_backdrop_blur, null)
    }
}
