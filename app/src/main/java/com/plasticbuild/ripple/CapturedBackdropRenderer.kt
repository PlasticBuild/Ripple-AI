package com.plasticbuild.ripple

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.PowerManager
import android.view.View
import androidx.core.content.ContextCompat

/** Event-driven app-owned panel blur. It never draws or replaces the full captured background. */
class CapturedBackdropRenderer(private val owner: View) : View.OnAttachStateChangeListener, AutoCloseable {
    private val app = owner.context.applicationContext
    private var attached = false
    private var closed = false
    private var radius = 0
    private val layer = CaptureBackdropLayer()
    private val appearance = AppearanceObserver.observe(owner, Runnable { refresh() })
    private val power = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = refresh()
    }

    init {
        owner.addOnAttachStateChangeListener(this)
        if (owner.isAttachedToWindow) onViewAttachedToWindow(owner)
    }

    private fun refresh() {
        // Battery Saver can disable Android's compositor blur, but this layer replays only
        // our already-held capture behind an explicit panel clip. It has no cross-window dependency.
        radius = BackdropBlurPolicy.captureRadiusPx(AppearancePreferences.blurDp(app),
            owner.resources.displayMetrics.density, !closed && attached, Build.VERSION.SDK_INT)
        if (radius == 0) layer.close()
        owner.invalidate()
    }

    /** The clip is panel-local; the matrix maps the sharp capture's view coordinates into it. */
    fun drawPanel(canvas: Canvas, bitmap: Bitmap, destination: RectF, clip: Path, imageRootToPanel: Matrix) {
        if (closed || !attached || !owner.isShown || owner.windowVisibility != View.VISIBLE) return
        layer.drawPanel(canvas, bitmap, destination, clip, imageRootToPanel, radius)
    }

    override fun onViewAttachedToWindow(view: View) {
        if (closed || attached) return
        attached = true
        ContextCompat.registerReceiver(app, power, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
    }
    override fun onViewDetachedFromWindow(view: View) {
        if (!attached) return
        attached = false; app.unregisterReceiver(power); radius = 0; layer.close()
    }
    override fun close() {
        if (closed) return
        onViewDetachedFromWindow(owner); closed = true; layer.close()
        appearance.close(); owner.removeOnAttachStateChangeListener(this)
    }
}
