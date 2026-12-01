package com.plasticbuild.ripple

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.ContentObserver
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import androidx.core.content.ContextCompat

/** Reconstructed Build 61 screen-processing material; owns no capture or model. */
class ScreenProcessingEffects(private val owner: View) : View.OnAttachStateChangeListener,
    ViewTreeObserver.OnWindowFocusChangeListener, AutoCloseable {
    private val app = owner.context.applicationContext
    private val prefs = app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    private var registered = false
    private var closed = false
    private var processing = false
    private var motion = false
    private var edges = true
    private var ripple = true
    private var duration = OverlayHazeGeometry.DEFAULT_DURATION_MS
    private var started = SystemClock.uptimeMillis()
    private var renderer: OverlayHazeRenderer? = null
    private var focusTree: ViewTreeObserver? = null
    private val repaint = Runnable { refresh() }
    private val tick = object : Runnable {
        override fun run() {
            if (!eligible()) return
            owner.invalidate()
            owner.postDelayed(this, 33L)
        }
    }
    private val preference = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> scheduleRefresh() }
    private val scaleObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = scheduleRefresh()
    }
    private val power = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = scheduleRefresh()
    }
    private val appearance = AppearanceObserver.observe(owner, Runnable { scheduleRefresh() })

    init {
        owner.addOnAttachStateChangeListener(this)
        if (owner.isAttachedToWindow) onViewAttachedToWindow(owner)
    }

    fun setProcessing(value: Boolean) {
        if (closed || processing == value) return
        processing = value
        if (value) started = SystemClock.uptimeMillis()
        refresh()
    }

    private fun eligible() = !closed && registered && processing && motion &&
        owner.isAttachedToWindow && owner.isShown && owner.hasWindowFocus() &&
        owner.windowVisibility == View.VISIBLE && ripple

    private fun scheduleRefresh() {
        if (!registered || closed) return
        owner.removeCallbacks(repaint)
        owner.post(repaint)
    }

    fun refresh() {
        owner.removeCallbacks(tick)
        if (closed) return
        val context = owner.context
        edges = OverlayHazePreferences.ctsEdgeLighting(context) && OverlayHazePreferences.edgeIntensity(context) > 0
        ripple = OverlayHazePreferences.optionalCtsRipple(context) && OverlayHazePreferences.rippleIntensity(context) > 0
        duration = OverlayHazePreferences.speedMillis(context)
        motion = InterfaceAnimations.enabled(context) && ValueAnimator.areAnimatorsEnabled() &&
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f &&
            app.getSystemService(PowerManager::class.java)?.isPowerSaveMode != true
        val palette = OverlayHazePreferences.palette(context)
        val density = context.resources.displayMetrics.density
        val edgeIntensity = OverlayHazePreferences.edgeIntensity(context)
        val rippleIntensity = OverlayHazePreferences.rippleIntensity(context)
        renderer = OverlayHazeRenderer(palette.primary, palette.secondary, palette.tertiary,
            density, edgeIntensity, rippleIntensity)
        owner.invalidate()
        if (eligible()) owner.postDelayed(tick, 33L)
    }

    /** Screen coordinates, after captured content and selection controls. */
    fun draw(canvas: Canvas) {
        if (closed || owner.width <= 0 || owner.height <= 0) return
        if (renderer == null) refresh()
        val animate = eligible()
        val elapsed = (SystemClock.uptimeMillis() - started).coerceAtLeast(0L)
        val material = renderer ?: return
        material.resize(owner.width.toFloat(), owner.height.toFloat())
        material.draw(canvas, showRipple = false, showEdges = edges,
            alphaScale = if (processing) 1f else .35f)
        if (animate && ripple) {
            material.draw(canvas, revealProgress = (elapsed % duration).toFloat() / duration,
                showRipple = true, showEdges = false)
        }
    }

    override fun onViewAttachedToWindow(view: View) {
        if (registered || closed) return
        registered = true
        prefs.registerOnSharedPreferenceChangeListener(preference)
        focusTree = owner.viewTreeObserver.also { it.addOnWindowFocusChangeListener(this) }
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, scaleObserver)
        ContextCompat.registerReceiver(app, power, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) = refresh()

    override fun onViewDetachedFromWindow(view: View) {
        owner.removeCallbacks(tick)
        owner.removeCallbacks(repaint)
        if (!registered) return
        registered = false
        prefs.unregisterOnSharedPreferenceChangeListener(preference)
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(this)
        focusTree = null
        app.contentResolver.unregisterContentObserver(scaleObserver)
        app.unregisterReceiver(power)
    }

    override fun close() {
        if (closed) return
        closed = true
        onViewDetachedFromWindow(owner)
        appearance.close()
        owner.removeOnAttachStateChangeListener(this)
    }
}
