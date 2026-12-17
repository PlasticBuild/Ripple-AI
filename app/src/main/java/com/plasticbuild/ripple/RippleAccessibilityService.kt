/*
 *
 *  * Copyright (C) 2025 AKS-Labs (original author)
 *  *
 *  * This program is free software: you can redistribute it and/or modify
 *  * it under the terms of the GNU General Public License as published by
 *  * the Free Software Foundation, either version 3 of the License, or
 *  * (at your option) any later version.
 *  *
 *  * This program is distributed in the hope that it will be useful,
 *  * but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  * GNU General Public License for more details.
 *  *
 *  * You should have received a copy of the GNU General Public License
 *  * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package com.plasticbuild.ripple

import com.plasticbuild.ripple.ActivationDisplays
import com.plasticbuild.ripple.OverlayRules
import com.plasticbuild.ripple.SettingsSession
import com.plasticbuild.ripple.ScreenshotWork
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraManager
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.BitmapShader
import android.graphics.Shader
import android.graphics.Matrix
import androidx.core.graphics.drawable.toBitmap
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Display
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.data.ActionType
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.data.GestureType
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import com.plasticbuild.ripple.data.OverlaySegment
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.utils.ImageUtils
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class RippleAccessibilityService : AccessibilityService(), ActivationDisplays.Host {
    private var windowManager: WindowManager? = null
    private val overlayViews = mutableListOf<View>()
    private val activationGates = mutableMapOf<View, com.plasticbuild.ripple.ActivationCaptureGate>()
    private val executor: Executor = ScreenshotWork.create()
    private lateinit var configManager: OverlayConfigurationManager
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val nativeNavigation = com.plasticbuild.ripple.ActivationNativeNavigation({ windows })
    private val activationPreviews = com.plasticbuild.ripple.ActivationAreaPreviews()
    private var displays: ActivationDisplays? = null
    @Volatile private var destroyed = false
    private var accessibilityConnected = false
    private val wakeRecovery = com.plasticbuild.ripple.ActivationWakeRecovery(mainHandler,
        ready = { !destroyed && accessibilityConnected && ::configManager.isInitialized && windowManager != null &&
            com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this) },
        restore = { restoreWakeActivation() })
    private val capturePending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val screenshotDeadline = com.plasticbuild.ripple.ScreenshotCallbackDeadline(mainHandler)
    private val captureLaunch = CaptureLaunchAcknowledgement(mainHandler)
    private var launchCaptureId: Long? = null
    private var launchCaptureBitmap: Bitmap? = null
    private var launchCapturePreview: ActivationCapturePreview? = null
    private data class TriggeredCapture(val owner: Any, val captureId: Long, val complete: (CaptureTriggerOutcome) -> Unit)
    private var triggeredCapture: TriggeredCapture? = null
    private var forwardingTaps = 0
    private var captureSequence = 0L
    private var screenReceiverRegistered = false
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) wakeRecovery.cancel()
            if (intent.action == Intent.ACTION_SCREEN_OFF || !com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(context)) {
                captureSequence++
                capturePending.set(false)
                screenshotDeadline.cancel()
                cancelCaptureLaunch()
                activationGates.values.forEach { it.cancel() }
                pendingHeldGate = null
                dismissHeldPreviewWindow()
                com.plasticbuild.ripple.HomeScreenSelection.serviceStopped()
                com.plasticbuild.ripple.OverlayNavigation.closed()
                BitmapRepository.clear()
            }
            if (destroyed) return
            if (intent.action == Intent.ACTION_SCREEN_OFF) clearActivationWindows()
            else wakeRecovery.request()
        }
    }
    private var pendingHeldGate: com.plasticbuild.ripple.ActivationCaptureGate? = null
    private var heldPreview: com.plasticbuild.ripple.ActivationCapturePreview? = null
    private var homeSelectionBubble: com.plasticbuild.ripple.HomeCaptureBubble? = null
    private var homeSelectionCapture: Runnable? = null
    private val overlayPrefs by lazy { getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE) }
    internal var copyTextManager: CopyTextOverlayManager? = null
    // Only actual window rejection belongs to ordinary recovery. A newly added view
    // may legitimately await its first attach and must not trigger a replacement loop.
    private var overlayRecoveryNeeded = false
    private val rebuild = Runnable {
        if (!destroyed && accessibilityConnected && ::configManager.isInitialized && !updateOverlay() && overlayRecoveryNeeded)
            wakeRecovery.request()
    }
    private val recoverDetachedActivation = Runnable {
        if (!destroyed && accessibilityConnected && ::configManager.isInitialized) wakeRecovery.request()
    }
    private val navigationInsets = com.plasticbuild.ripple.ActivationNavigationInsets { nativeNavigation.clear(); scheduleOverlay() }
    private val captureVisibility = Runnable {
        if (!destroyed) {
            val captureChanged = com.plasticbuild.ripple.OverlayNavigation.refreshVisibility(this)
            val externalChanged = com.plasticbuild.ripple.ExternalActivityGuard.refreshVisibility(this)
            if (captureChanged || externalChanged) scheduleOverlay()
            updateCaptureEvents()
        }
    }
    private fun trackingWindowVisibility() = com.plasticbuild.ripple.OverlayNavigation.trackingVisibility || com.plasticbuild.ripple.ExternalActivityGuard.trackingVisibility
    private fun activationBlocked() = com.plasticbuild.ripple.OverlayNavigation.blocksActivation() || com.plasticbuild.ripple.ExternalActivityGuard.blocksActivation
    private fun scheduleCaptureVisibility() {
        mainHandler.removeCallbacks(captureVisibility)
        if (trackingWindowVisibility()) mainHandler.postDelayed(captureVisibility, 160L)
    }
    private fun updateCaptureEvents() {
        val next = if (trackingWindowVisibility()) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
        val info = serviceInfo ?: return
        if (info.eventTypes != next) { info.eventTypes = next; serviceInfo = info }
    }
    private val overlayPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if(key == "overlay_config" && !ActivationDisplays.isRebinding()) scheduleOverlay()
    }
    private fun scheduleOverlay() { mainHandler.removeCallbacks(rebuild); mainHandler.post(rebuild) }
    private fun applyExternalActivityState() {
        if (destroyed || !accessibilityConnected) return
        // A temporary attachment control must not obscure a camera or file picker.
        if (com.plasticbuild.ripple.ExternalActivityGuard.blocksActivation)
            homeSelectionBubble?.ticket?.let { com.plasticbuild.ripple.HomeScreenSelection.cancel(it.id) }
        updateCaptureEvents()
        if (::configManager.isInitialized && !updateOverlay() && overlayRecoveryNeeded) wakeRecovery.request()
        scheduleCaptureVisibility()
    }
    override fun activationContext(): Context = this
    override fun activationManager(): WindowManager? = windowManager
    override fun activationManager(manager: WindowManager) { windowManager = manager }
    override fun activationViews(): MutableList<View> = overlayViews
    override fun activationBubble(): View? = null
    override fun activationBubble(view: View?) {}
    override fun rebuildActivation() {
        if (!updateOverlay() && overlayRecoveryNeeded) wakeRecovery.request()
        homeSelectionBubble?.rebind()
    }
    override fun activationDisplays(): ActivationDisplays? = displays

    override fun onServiceConnected() {
        super.onServiceConnected()
        DebugDiagnostics.record(this, DiagnosticEvent.CTS_CONNECTED)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        configManager = OverlayConfigurationManager(this)
        accessibilityConnected = true
        com.plasticbuild.ripple.ExternalActivityGuard.initialize(this)
        com.plasticbuild.ripple.ExternalActivityGuard.refreshVisibility(this)
        serviceInfo = serviceInfo.apply {
            eventTypes = if (trackingWindowVisibility()) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
            flags = (flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) and android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
        }
        overlayPrefs.registerOnSharedPreferenceChangeListener(overlayPrefsListener)
        displays?.close()
        displays = ActivationDisplays.connect(this)
        wakeRecovery.request()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        displays?.configurationChanged()
    }
    private fun removeActivationView(view: View) {
        overlayViews.remove(view)
        activationGates.remove(view)?.cancel()
        runCatching { windowManager?.removeViewImmediate(view) }
    }
    private fun clearActivationWindows(cancelWake: Boolean = true) {
        mainHandler.removeCallbacks(recoverDetachedActivation)
        if (cancelWake) wakeRecovery.cancel()
        nativeNavigation.clear()
        activationPreviews.close()
        overlayViews.toList().forEach(::removeActivationView)
        navigationInsets.close()
    }
    private fun restoreWakeActivation(): Boolean = updateOverlay()
    private fun updateOverlay(): Boolean {
        overlayRecoveryNeeded = false
        if (!com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this)) {
            // Configuration callbacks can race USER_PRESENT while keyguard is still
            // clearing. Remove the windows but preserve the bounded readiness retry.
            clearActivationWindows(cancelWake = false)
            return false
        }
        if (com.plasticbuild.ripple.ExternalActivityGuard.blocksActivation || homeSelectionBubble != null) {
            // A camera/picker must receive real touches directly, not accessibility
            // reinjection. Remove even preview windows until that task is hidden.
            clearActivationWindows()
            return true // Deliberately suppressed until the existing visibility guard clears.
        }
        // Android can detach an activation window without changing its saved
        // geometry. Recover on every rebuild (including app resume), not only a
        // screen-on retry. A detach removes the gate; a view awaiting its first
        // attach already has one and must not be repeatedly replaced.
        val stale = overlayViews.filter { it !in activationGates }
        if (stale.isNotEmpty()) {
            stale.forEach(::removeActivationView)
            navigationInsets.close()
        }
        val config = configManager.getConfig()
        val active = OverlayRules.active(this)
        val segments = config.segments.withIndex().filter { OverlayRules.matches(this, active, it.value.targetScreen, it.value.targetOrientation) }
        val context = ActivationDisplays.overlayContext(this)
        if (segments.isEmpty()) navigationInsets.close() else navigationInsets.bind(context, windowManager)
        val accent = com.plasticbuild.ripple.ThemeSupport.accent(context)
        val preview = SettingsSession.preview()
        if (preview) activationPreviews.begin(context, windowManager) else activationPreviews.close()
        var restored = true
        while(overlayViews.size > segments.size) {
            removeActivationView(overlayViews.last())
        }
        segments.forEachIndexed { index, entry ->
            val segment = entry.value
            val existing = overlayViews.getOrNull(index)
            val params = WindowManager.LayoutParams(segment.width, segment.height,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START; x = segment.xOffset; y = segment.yOffset
                // A completed hold retains its original touch target until UP/CANCEL.
                // Cancelling that bottom-edge stream merely because CTS opened can
                // let Android's navigation monitor change the underlying task.
                if (forwardingTaps > 0 || (com.plasticbuild.ripple.OverlayNavigation.captureOpen && !preview && existing?.let { activationGates[it]?.retainsTouch } != true))
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            com.plasticbuild.ripple.ActivationGeometry.apply(this, params, segment)
            navigationInsets.fit(params, segment.coverNavigationButtons)
            if (preview && !activationPreviews.show(index, params, accent, entry.index == config.activeSegmentIndex)) {
                restored = false
                overlayRecoveryNeeded = true
            }
            val view = existing ?: View(context).apply {
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        activationGates.remove(v)?.cancel()
                        // Intentional removal retires membership first; display rebinding
                        // owns its own replacement. Never add inside Android's remove callback.
                        if (!destroyed && accessibilityConnected && v in overlayViews && !ActivationDisplays.isRebinding()) {
                            mainHandler.removeCallbacks(recoverDetachedActivation)
                            mainHandler.post(recoverDetachedActivation)
                        }
                    }
                })
            }
            val old = existing?.layoutParams as? WindowManager.LayoutParams
            if(existing == null) {
                if(runCatching { windowManager?.addView(view, params) }.isFailure) {
                    restored = false
                    overlayRecoveryNeeded = true
                    return@forEachIndexed
                }
                overlayViews.add(view)
            } else if(old == null || old.width != params.width || old.height != params.height || old.x != params.x || old.y != params.y || old.flags != params.flags) {
                if (runCatching { windowManager?.updateViewLayout(view, params) }.isFailure) {
                    removeActivationView(view)
                    restored = false
                    overlayRecoveryNeeded = true
                    scheduleOverlay()
                    return@forEachIndexed
                }
            }
            view.background = null
            view.elevation = 0f
            val binding = segment to entry.index
            if(view.tag != binding) { view.tag = binding; attachTouchListener(view, segment, index) }
        }
        if (preview) activationPreviews.trim(segments.size)
        return restored && overlayViews.size == segments.size && overlayViews.withIndex().all { (index, view) ->
            view.isAttachedToWindow && view in activationGates && view.tag == (segments[index].value to segments[index].index)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouchListener(view: View, segment: OverlaySegment, segmentIndex: Int) {
        val captureGate = com.plasticbuild.ripple.ActivationCaptureGate(mainHandler)
        captureGate.onCapturedHoldCancelled = {
            if (pendingHeldGate === captureGate) {
                pendingHeldGate = null
                dismissHeldPreviewWindow()
                com.plasticbuild.ripple.OverlayNavigation.closed()
                BitmapRepository.clear()
                scheduleOverlay()
            }
        }
        activationGates.put(view, captureGate)?.cancel()
        val binding = view.tag
        fun run(gesture: GestureType): Boolean {
            if(activationBlocked()) return false
            val action = segment.gestures[gesture] ?: ActionType.NONE
            if(action == ActionType.NONE) return false
            if (action == ActionType.CTS_AUTO || action == ActionType.CTS_LENS || action == ActionType.CTS_MULTI) {
                captureGate.capture(completedHold = gesture == GestureType.LONG_PRESS) {
                    if (!destroyed && view.isAttachedToWindow && view.tag == binding &&
                        !capturePending.get() && !activationBlocked()) {
                        performAction(action, segment, gesture,
                            captureGate.takeIf { gesture == GestureType.LONG_PRESS })
                    }
                }
            } else performAction(action, segment, gesture)
            return true
        }
        var nativeTap: com.plasticbuild.ripple.ActivationNativeNavigation.Hit? = null
        val singleTap = com.plasticbuild.ripple.ActivationSingleTap(segment.gestures) { event ->
            if (view.isAttachedToWindow) propagateSingleTap(view,event,
                nativeTap?.takeIf { it.contains(event.rawX, event.rawY) })
        }
        val listener = object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent) = run(GestureType.DOUBLE_TAP)
            override fun onLongPress(e: MotionEvent) {
                // The shared timer starts on DOWN and owns long-press dispatch.
            }
            override fun onSingleTapUp(e: MotionEvent) = singleTap.up(e)
            override fun onSingleTapConfirmed(e: MotionEvent) = singleTap.confirmed(e)
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if(e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if(kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                    return kotlin.math.abs(dx) > 100 && kotlin.math.abs(velocityX) > 100 && run(if(dx > 0) GestureType.SWIPE_RIGHT else GestureType.SWIPE_LEFT)
                }
                if(kotlin.math.abs(dy) <= 50 || kotlin.math.abs(velocityY) <= 100) return false
                if(dy < 0) return run(GestureType.SWIPE_UP)
                if(run(GestureType.SWIPE_DOWN)) return true
                val screenWidth = ActivationDisplays.overlayContext(this@RippleAccessibilityService).resources.displayMetrics.widthPixels
                val fullWidth = (view.layoutParams as? WindowManager.LayoutParams)?.width ?: segment.width
                val action = if(segmentIndex == 0 && fullWidth >= screenWidth && e1.rawX >= screenWidth / 2f) GLOBAL_ACTION_QUICK_SETTINGS else GLOBAL_ACTION_NOTIFICATIONS
                return performGlobalAction(action)
            }
        }
        val detector = GestureDetector(this, listener)
        var lastTap = 0L
        var taps = 0
        var downX = 0f
        var downY = 0f
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        view.setOnTouchListener { _, event ->
            val retainedTouch = captureGate.retainsTouch
            if(event.actionMasked == MotionEvent.ACTION_DOWN) {
                val display = view.display
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                display?.getRealMetrics(metrics)
                val screenHeight = metrics.heightPixels.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
                val screenWidth = metrics.widthPixels.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                captureGate.down(com.plasticbuild.ripple.ActivationCaptureGate.inNavigationArea(view, event.rawY, screenHeight))
                nativeTap = nativeNavigation.at(display?.displayId ?: Display.DEFAULT_DISPLAY,
                    screenWidth, screenHeight, windowManager, event.rawX, event.rawY)
                singleTap.down(nativeTap != null, detector, listener)
                if ((segment.gestures[GestureType.LONG_PRESS] ?: ActionType.NONE) != ActionType.NONE) {
                    val holdDownTime = event.downTime
                    captureGate.whenHoldReady(com.plasticbuild.ripple.OverlayLaunchDelay.read(this).toLong()) {
                        // Short custom holds can finish before Android's own hold timeout.
                        // Cancel tap recognition so releasing cannot forward a tap to the source app.
                        val cancel = MotionEvent.obtain(holdDownTime, android.os.SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                        try { detector.onTouchEvent(cancel) } finally { cancel.recycle() }
                        run(GestureType.LONG_PRESS)
                    }
                }
                downX = event.rawX; downY = event.rawY
                val now = android.os.SystemClock.uptimeMillis()
                taps = if (nativeTap != null) 0 else if(now - lastTap < 400) taps + 1 else 1
                lastTap = if (nativeTap != null) 0 else now
                if(nativeTap == null && taps == 3 && run(GestureType.TRIPLE_TAP)) {
                    captureGate.cancelHold()
                    taps = 0
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    detector.onTouchEvent(cancel); cancel.recycle()
                    return@setOnTouchListener true
                }
            }
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                val dx = event.rawX - downX; val dy = event.rawY - downY
                if (dx * dx + dy * dy > slop * slop) captureGate.cancelHold()
            }
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_UP -> captureGate.up()
                MotionEvent.ACTION_CANCEL -> captureGate.touchCancelled()
                MotionEvent.ACTION_POINTER_DOWN -> captureGate.cancel()
            }
            if (retainedTouch && !captureGate.retainsTouch) scheduleOverlay()
            true
        }
    }

    private fun performAction(action: ActionType, segment: OverlaySegment, gesture: GestureType,
        heldGate: com.plasticbuild.ripple.ActivationCaptureGate? = null) {
        if (action == ActionType.NONE) return
        
        // CTS activation feedback is emitted once by OverlayActivity using its settings.
        if (action != ActionType.CTS_AUTO && action != ActionType.CTS_LENS && action != ActionType.CTS_MULTI) {
        // Haptic feedback for action trigger
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } else {
             @Suppress("DEPRECATION")
            vibrator.vibrate(10)
        }

        }
        when(action) {
            ActionType.SCREENSHOT -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            ActionType.FLASHLIGHT -> toggleFlashlight()
            ActionType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            ActionType.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            ActionType.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            ActionType.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            }
            ActionType.OPEN_NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            ActionType.OPEN_QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            ActionType.OPEN_APP -> {
                // Open App Logic
                val packageName = segment.gestureData[gesture]
                if (!packageName.isNullOrEmpty()) {
                    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launchIntent)
                    }
                }
            }
            ActionType.CTS_AUTO -> {
                 // Respect Global Preference
                 performCapture(null, heldGate = heldGate)
            }
            ActionType.CTS_LENS -> {
                 // Force Lens Mode for this session only
                 performCapture(true, heldGate = heldGate)
            }
            ActionType.CTS_MULTI -> {
                 // Force Multi Mode for this session only
                 performCapture(false, heldGate = heldGate)
            }
            ActionType.SPLIT_SCREEN -> {
                 val success = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                 if (!success) {
                     android.widget.Toast.makeText(this, getString(R.string.toast_split_screen_failed), android.widget.Toast.LENGTH_SHORT).show()
                 }
            }
            ActionType.SCROLL_TOP -> performScroll(true)
            ActionType.SCROLL_BOTTOM -> performScroll(false)
            ActionType.SCREEN_OFF -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                     android.widget.Toast.makeText(this, getString(R.string.toast_screen_off_requires_api), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            ActionType.TOGGLE_AUTO_ROTATE -> toggleAutoRotate()
            ActionType.MEDIA_PLAY_PAUSE -> injectMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            ActionType.MEDIA_NEXT -> injectMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
            ActionType.MEDIA_PREVIOUS -> injectMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            else -> {}
        }
    }
    
    // Helpers for new actions
    
    private fun performScroll(toTop: Boolean) {
        android.util.Log.d("CTS_Scroll", "performScroll called - toTop=$toTop")
        
        // We simulate multiple quick swipes instead of one long one
        // This is more reliable and less likely to be cancelled
        val displayMetrics = resources.displayMetrics
        val centerX = displayMetrics.widthPixels / 2f
        
        // Perform 3 quick swipes with delays
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        
        for (i in 0..2) {
            handler.postDelayed({
                // Scroll To Top = Swipe DOWN (drag content down, revealing top)
                // Scroll To Bottom = Swipe UP (drag content up, revealing bottom)
                val startY = if (toTop) displayMetrics.heightPixels * 0.3f else displayMetrics.heightPixels * 0.7f
                val endY = if (toTop) displayMetrics.heightPixels * 0.7f else displayMetrics.heightPixels * 0.3f
                
                android.util.Log.d("CTS_Scroll", "Scroll swipe #${i+1} - toTop=$toTop, centerX=$centerX, startY=$startY, endY=$endY")
                
                val path = android.graphics.Path().apply {
                    moveTo(centerX, startY)
                    lineTo(centerX, endY)
                }
                // Shorter, faster swipes (200ms each)
                val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 200)
                val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
                
                val success = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        android.util.Log.d("CTS_Scroll", "Scroll swipe #${i+1} COMPLETED")
                    }
                    
                    override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        android.util.Log.e("CTS_Scroll", "Scroll swipe #${i+1} CANCELLED")
                    }
                }, null)
                
                android.util.Log.d("CTS_Scroll", "Scroll swipe #${i+1} dispatched: $success")
            }, i * 250L) // 250ms delay between each swipe
        }
    }
    
    private fun injectMediaKey(keyCode: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val eventTime = android.os.SystemClock.uptimeMillis()
        
        val downEvent = android.view.KeyEvent(eventTime, eventTime, android.view.KeyEvent.ACTION_DOWN, keyCode, 0)
        val upEvent = android.view.KeyEvent(eventTime, eventTime, android.view.KeyEvent.ACTION_UP, keyCode, 0)
        
        audioManager.dispatchMediaKeyEvent(downEvent)
        audioManager.dispatchMediaKeyEvent(upEvent)
    }
    
    private fun toggleAutoRotate() {
        if (android.provider.Settings.System.canWrite(this)) {
            val current = android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0)
            val next = if (current == 1) 0 else 1
            android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, next)
            android.widget.Toast.makeText(this, getString(R.string.toast_auto_rotate, if (next == 1) getString(R.string.status_on) else getString(R.string.status_off)), android.widget.Toast.LENGTH_SHORT).show()
        } else {
             android.widget.Toast.makeText(this, getString(R.string.toast_auto_rotate_permission), android.widget.Toast.LENGTH_SHORT).show()
             val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                 data = android.net.Uri.parse("package:$packageName")
                 addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
             }
             startActivity(intent)
        }
    }
    
    // Pass-through Logic for Single Tap
    // We must temporarily make the window UNTOUCHABLE so the injected gesture falls through to the app below.
    // Otherwise, the injected tap hits our own overlay (loop/blocked).
    private fun propagateSingleTap(view: View,event:MotionEvent,nativeHit:com.plasticbuild.ripple.ActivationNativeNavigation.Hit?) {
        val callback=android.os.SystemClock.uptimeMillis()
        if(destroyed || !view.isAttachedToWindow || capturePending.get() || activationBlocked())return
        val started=android.os.SystemClock.uptimeMillis()
        val route=nativeHit?.activate(::performGlobalAction)
            ?: com.plasticbuild.ripple.ActivationNativeNavigation.Route("gesture-deferred",false)
        val finished=android.os.SystemClock.uptimeMillis()
        nativeNavigation.recordTiming(com.plasticbuild.ripple.ActivationNativeNavigation.TapTiming(event.downTime,event.eventTime,
            callback,started,finished,route.name,nativeHit?.action ?: 0,route.accepted))
        if(route.accepted)return
        // The verified native node disappeared or both native APIs declined.
        // Keep the established synthetic fallback and its forwarding lease.
        propagateSingleTap(view,event.rawX,event.rawY,null)
    }

    // Kept for ordinary taps and existing four-argument host fixtures.
    private fun propagateSingleTap(view: View, x: Float, y: Float, nativeAction: Int? = null) {
        if(destroyed || !view.isAttachedToWindow || capturePending.get() || activationBlocked()) return
        // A verified physical Home/Back/Recents button uses Android's own
        // action immediately on release, without tap confirmation or injection.
        if (nativeAction != null && performGlobalAction(nativeAction)) return
        // Rebuilds during an injected tap must preserve the temporary touch
        // exclusion, including newly rebound windows on a resolution change.
        forwardingTaps++
        val disabled = overlayViews.filter { it.isAttachedToWindow }.mapNotNull { overlay ->
            val params = overlay.layoutParams as? WindowManager.LayoutParams ?: return@mapNotNull null
            if(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) return@mapNotNull null
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if(runCatching { windowManager?.updateViewLayout(overlay,params) }.isSuccess) overlay else null
        }
        var restored = false
        var restoreTimeout: Runnable? = null
        fun restore() {
            if (restored) return
            restored = true
            forwardingTaps = (forwardingTaps - 1).coerceAtLeast(0)
            restoreTimeout?.let(mainHandler::removeCallbacks)
            disabled.forEach { overlay ->
                if(overlay.isAttachedToWindow) {
                    val params = overlay.layoutParams as? WindowManager.LayoutParams
                    if(params != null) {
                        if(forwardingTaps == 0 && !com.plasticbuild.ripple.ExternalActivityGuard.blocksActivation && (!com.plasticbuild.ripple.OverlayNavigation.captureOpen || SettingsSession.preview())) params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        runCatching { windowManager?.updateViewLayout(overlay,params) }
                    }
                }
            }
            if (!destroyed) scheduleOverlay()
        }
        // Even a missing/cancelled OEM gesture callback must not permanently
        // disable activation. Completion normally restores it after the tap.
        restoreTimeout = Runnable { restore() }
        mainHandler.postDelayed(requireNotNull(restoreTimeout), 2_000L)
        mainHandler.postDelayed({
            if(destroyed || !view.isAttachedToWindow || capturePending.get() || activationBlocked()) { restore(); return@postDelayed }
            val path = android.graphics.Path().apply { moveTo(x,y) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path,0,50)
            val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
            val accepted = runCatching {
                dispatchGesture(gesture,object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) { restore() }
                    override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) { restore() }
                },mainHandler)
            }.getOrDefault(false)
            if(!accepted) restore()
        },100)
    }

    private fun toggleFlashlight() {
         try {
            val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList[0]
            // This is tricky because we don't know current state easily without callback.
            // For now, let's assume valid flash.
            // A robust implementation needs a callback to track state.
            // We'll just try to turn it on for a second for testing or we need a tracked state.
            // Let's implement a simple tracking using static var or prefs?
            // Or just ignore toggle for now and just turn ON? No, user expects toggle.
            // Let's use a static state?
            if (isFlashlightOn) {
                cameraManager.setTorchMode(cameraId, false)
                isFlashlightOn = false
            } else {
                cameraManager.setTorchMode(cameraId, true)
                isFlashlightOn = true
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    internal fun showHomeSelection(ticket: com.plasticbuild.ripple.ScreenSelectionTicket): Boolean {
        if (destroyed || !::configManager.isInitialized || capturePending.get() || !com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this) ||
            com.plasticbuild.ripple.ExternalActivityGuard.blocksActivation || !com.plasticbuild.ripple.HomeScreenSelection.valid(ticket)) {
            android.util.Log.i("HomeCaptureBubble", "Capture control unavailable: connected=${!destroyed && ::configManager.isInitialized}, screenshotPending=${capturePending.get()}, pickerVisible=${com.plasticbuild.ripple.ExternalActivityGuard.blocksActivation}, destinationValid=${com.plasticbuild.ripple.HomeScreenSelection.valid(ticket)}")
            return false
        }
        homeSelectionBubble?.close()
        val bubble = com.plasticbuild.ripple.HomeCaptureBubble(ticket,
            { ActivationDisplays.overlayContext(this) }, { windowManager },
            { captureHomeSelection(ticket) }, { com.plasticbuild.ripple.HomeScreenSelection.cancel(ticket.id) })
        homeSelectionBubble = bubble
        if (!bubble.show()) { homeSelectionBubble = null; bubble.close(); return false }
        // Navigation remains entirely user-controlled, including the Home gesture.
        updateOverlay()
        return true
    }

    internal fun dismissHomeSelection(ticketId: String) {
        val bubble = homeSelectionBubble?.takeIf { it.ticket.id == ticketId } ?: return
        homeSelectionCapture?.let { mainHandler.removeCallbacks(it) }; homeSelectionCapture = null
        bubble.close(); homeSelectionBubble = null
        if (!destroyed && ::configManager.isInitialized) scheduleOverlay()
    }

    private fun captureHomeSelection(ticket: com.plasticbuild.ripple.ScreenSelectionTicket) {
        val bubble = homeSelectionBubble?.takeIf { it.ticket === ticket } ?: return
        if (!com.plasticbuild.ripple.HomeScreenSelection.beginCapture(this, ticket)) return
        bubble.hideBeforeCapture()
        val failed = {
            if (com.plasticbuild.ripple.HomeScreenSelection.canCapture(ticket.id, ticket.target)) {
                com.plasticbuild.ripple.HomeScreenSelection.cancel(ticket.id)
                android.widget.Toast.makeText(this, "The screen couldn't be captured. Try selecting a screen area again.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        // Remove the window synchronously, then let the compositor present its absence.
        // The ticket check prevents cancellation/chat changes from capturing later.
        val capture = Runnable {
            homeSelectionCapture = null
            if (com.plasticbuild.ripple.HomeScreenSelection.canCapture(ticket.id, ticket.target) &&
                !performCapture(false, ticket.target, failed, ticket.id)) failed()
        }
        homeSelectionCapture = capture
        mainHandler.postDelayed(capture, 160L)
    }

    private fun performCapture(searchModeOverride: Boolean? = null, homeLumoTarget: String? = null,
        onFailure: (() -> Unit)? = null, homeSelectionRequestId: String? = null,
        heldGate: com.plasticbuild.ripple.ActivationCaptureGate? = null): Boolean {
        if (homeLumoTarget != null && !com.plasticbuild.ripple.HomeScreenSelection.canCapture(homeSelectionRequestId, homeLumoTarget)) return false
        if (homeLumoTarget == null && homeSelectionBubble != null) return false
        // Keep a second entry point from replacing the bitmap underneath a
        // held preview before its interactive Activity has taken ownership.
        if (pendingHeldGate != null || heldPreview != null) return false
        if(destroyed || !accessibilityConnected || !::configManager.isInitialized || windowManager == null ||
            !com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this) || !capturePending.compareAndSet(false, true)) return false
        val captureId = ++captureSequence
        pendingHeldGate = heldGate
        if(Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            capturePending.set(false)
            heldGate?.cancel()
            android.widget.Toast.makeText(this, "Screen capture requires Android 11 or newer", android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        screenshotDeadline.start(captureId) {
            if (captureId == captureSequence && capturePending.compareAndSet(true, false)) {
                captureSequence++ // Reject and recycle any late screenshot callback.
                if (heldGate != null && pendingHeldGate === heldGate) {
                    pendingHeldGate = null
                    heldGate.cancel()
                }
                android.util.Log.w("Ripple", "Screenshot callback timed out; capture can retry")
                onFailure?.invoke()
            }
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    var wrapped: Bitmap? = null
                    val copy = try {
                        if(destroyed) null else {
                            wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                            wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        }
                    } catch(error: Exception) {
                        android.util.Log.e("Ripple", "Could not copy screenshot", error)
                        null
                    } finally {
                        wrapped?.recycle()
                        hardwareBuffer.close()
                    }
                    if(copy == null) {
                        mainHandler.post {
                            if (captureId != captureSequence) return@post
                            screenshotDeadline.complete(captureId)
                            capturePending.set(false)
                            if (heldGate != null && pendingHeldGate === heldGate) heldGate.cancel()
                            onFailure?.invoke()
                        }
                        return
                    }
                    val screenshotReadyUptimeMs = if (BuildConfig.DEBUG) android.os.SystemClock.uptimeMillis() else 0L
                    mainHandler.post {
                        if (captureId != captureSequence) { copy.recycle(); return@post }
                        screenshotDeadline.complete(captureId)
                        capturePending.set(false)
                        if(destroyed || !com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this@RippleAccessibilityService) || heldGate?.capturedHoldValid == false ||
                            (heldGate != null && pendingHeldGate !== heldGate)) {
                            copy.recycle()
                            if (heldGate != null && pendingHeldGate === heldGate) heldGate.cancel()
                            onFailure?.invoke(); return@post
                        }
                        val retainSnapshot = if (homeLumoTarget == null) true else {
                            com.plasticbuild.ripple.HomeScreenSelection.captureRetention(homeSelectionRequestId, homeLumoTarget)
                                ?: run { copy.recycle(); return@post }
                        }
                        if (homeLumoTarget != null && !com.plasticbuild.ripple.HomeScreenSelection.captured(homeSelectionRequestId, homeLumoTarget)) {
                            copy.recycle(); return@post
                        }
                        homeSelectionRequestId?.let { dismissHomeSelection(it) }
                        BitmapRepository.finishCapture(BitmapRepository.getScreenshot())
                        BitmapRepository.clear()
                        BitmapRepository.setScreenshot(copy, if (retainSnapshot) this@RippleAccessibilityService else null)
                        homeLumoTarget?.let { target -> com.plasticbuild.ripple.LumoSupport.conversation(target)?.let { BitmapRepository.setGhost(copy,it.ghost) } }
                        try {
                            if (heldGate == null) {
                                if (!launchOverlay(searchModeOverride, homeLumoTarget, homeSelectionRequestId, captureId = captureId)) onFailure?.invoke()
                            }
                            else {
                                val previewVisible = heldGate.needsHeldPreview && windowManager?.let { manager ->
                                    com.plasticbuild.ripple.ActivationCapturePreview(ActivationDisplays.overlayContext(this@RippleAccessibilityService), manager)
                                        .let { preview ->
                                            if (preview.show(copy, heldGate.holdDownUptimeMs, screenshotReadyUptimeMs)) {
                                                heldPreview = preview
                                                com.plasticbuild.ripple.OverlayNavigation.opened()
                                                com.plasticbuild.ripple.FeedbackHaptics.onActivation(this@RippleAccessibilityService)
                                                scheduleOverlay()
                                                android.util.Log.i("RippleAccess", "Held capture preview visible before release")
                                                true
                                            } else { preview.close(); false }
                                        }
                                } == true
                                val queued = heldGate.afterHeldRelease {
                                    if (!destroyed && captureId == captureSequence && com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this@RippleAccessibilityService) && pendingHeldGate === heldGate) {
                                        pendingHeldGate = null
                                        try {
                                            if (!launchOverlay(searchModeOverride, homeLumoTarget, homeSelectionRequestId, previewVisible, captureId)) onFailure?.invoke()
                                        }
                                        catch (error: RuntimeException) {
                                            dismissHeldPreviewWindow()
                                            com.plasticbuild.ripple.OverlayNavigation.closed()
                                            BitmapRepository.clear()
                                            android.util.Log.w("Ripple", "Could not open held screen selection", error)
                                            onFailure?.invoke()
                                        }
                                    }
                                }
                                if (!queued) heldGate.cancel()
                            }
                        }
                        catch (error: RuntimeException) {
                            heldGate?.cancel()
                            homeSelectionRequestId?.let { com.plasticbuild.ripple.HomeScreenSelection.cancel(it) }
                            android.util.Log.w("Ripple", "Could not open screen selection", error)
                            onFailure?.invoke()
                        }
                    }
                }
                override fun onFailure(errorCode: Int) {
                    android.util.Log.w("Ripple", "Screenshot failed: $errorCode")
                    mainHandler.post {
                        if (captureId != captureSequence) return@post
                        screenshotDeadline.complete(captureId)
                        capturePending.set(false)
                        if (heldGate != null && pendingHeldGate === heldGate) heldGate.cancel()
                        onFailure?.invoke()
                    }
                }
            })
        } catch(error: RuntimeException) {
            screenshotDeadline.complete(captureId)
            capturePending.set(false)
            heldGate?.cancel()
            android.util.Log.w("Ripple", "Screenshot request failed", error)
            return false
        }
        return true
    }

    private fun dismissHeldPreviewWindow() {
        heldPreview?.close(); heldPreview = null
    }

    private fun finishTriggeredCapture(id: Long, outcome: CaptureTriggerOutcome) {
        val request = triggeredCapture?.takeIf { it.captureId == id } ?: return
        triggeredCapture = null // Completion may destroy the transparent trigger Activity.
        request.complete(outcome)
    }

    private fun clearLaunchCapture() {
        launchCaptureId = null; launchCaptureBitmap = null; launchCapturePreview = null
    }

    private fun cancelCaptureLaunch() {
        val abandonedCapture = launchCaptureBitmap.takeIf { captureLaunch.awaitingAcknowledgement }
        val preview = launchCapturePreview
        captureLaunch.cancel(); clearLaunchCapture()
        // Retire only this launch's cover: its token can no longer release it.
        // An acknowledged Activity keeps its bitmap/navigation ownership.
        if (preview != null && heldPreview === preview) dismissHeldPreviewWindow()
        if (abandonedCapture != null && BitmapRepository.getScreenshot() === abandonedCapture) {
            BitmapRepository.clear(); OverlayNavigation.closed()
            if (!destroyed && accessibilityConnected) scheduleOverlay()
        }
        triggeredCapture?.let { finishTriggeredCapture(it.captureId, CaptureTriggerOutcome.FAILED) }
    }

    private fun requestTriggeredCapture(owner: Any, complete: (CaptureTriggerOutcome) -> Unit): CaptureTriggerStatus {
        if (destroyed || !accessibilityConnected || !::configManager.isInitialized || windowManager == null)
            return CaptureTriggerStatus.WAITING_FOR_SERVICE
        if (!ScreenSessionDismissal.captureAllowed(this)) return CaptureTriggerStatus.UNAVAILABLE
        if (triggeredCapture != null || capturePending.get() || pendingHeldGate != null || heldPreview != null || activationBlocked())
            return CaptureTriggerStatus.BUSY
        val accepted = performCapture(onFailure = {
            triggeredCapture?.takeIf { it.owner === owner }?.let { finishTriggeredCapture(it.captureId, CaptureTriggerOutcome.FAILED) }
        })
        if (!accepted) return CaptureTriggerStatus.UNAVAILABLE
        triggeredCapture = TriggeredCapture(owner, captureSequence, complete)
        return CaptureTriggerStatus.STARTED
    }

    private fun cancelTriggeredCaptureOwner(owner: Any) {
        val request = triggeredCapture?.takeIf { it.owner === owner } ?: return
        triggeredCapture = null
        if (request.captureId != captureSequence) return
        // Only an unacknowledged tile owner can reach here; late screenshot callbacks recycle.
        captureSequence++
        screenshotDeadline.cancel(); capturePending.set(false)
        val capture = launchCaptureBitmap.takeIf { launchCaptureId == request.captureId }
        val preview = launchCapturePreview.takeIf { launchCaptureId == request.captureId }
        captureLaunch.cancel(); clearLaunchCapture()
        if (preview != null && heldPreview === preview) dismissHeldPreviewWindow()
        // A saved snapshot can replace the repository without changing captureSequence.
        if (capture != null && BitmapRepository.getScreenshot() === capture) {
            BitmapRepository.clear(); OverlayNavigation.closed()
        }
        if (!destroyed && accessibilityConnected) scheduleOverlay()
    }

    fun launchOverlay(searchModeOverride: Boolean? = null, homeLumoTarget: String? = null,
        homeSelectionRequestId: String? = null, captureAlreadyVisible: Boolean = false,
        captureId: Long = captureSequence): Boolean {
        if (captureId != captureSequence) return false
        if (destroyed || !accessibilityConnected || !com.plasticbuild.ripple.ScreenSessionDismissal.captureAllowed(this)) {
            pendingHeldGate?.cancel(); dismissHeldPreviewWindow(); BitmapRepository.clear()
            com.plasticbuild.ripple.OverlayNavigation.closed()
            return false
        }
        android.util.Log.d("RippleAccess", "AccessibilityService launching OverlayActivity")
        // Keep the first complete capture above a source IME until the new
        // Activity has observed that its hide animation really has finished.
        val previewVisible = captureAlreadyVisible || windowManager?.let { manager ->
            BitmapRepository.getScreenshot()?.let { capture ->
                com.plasticbuild.ripple.ActivationCapturePreview(ActivationDisplays.overlayContext(this),manager).let { preview ->
                    if(preview.show(capture)){heldPreview=preview;com.plasticbuild.ripple.FeedbackHaptics.onActivation(this);true}else{preview.close();false}
                }
            }
        } == true
        if(!previewVisible){
            // The IME handoff requires a real above-keyboard cover. Do not
            // expose a half-launched capture when Android rejects that window.
            dismissHeldPreviewWindow();BitmapRepository.clear();com.plasticbuild.ripple.OverlayNavigation.closed()
            com.plasticbuild.ripple.HomeScreenSelection.cancelSelection(homeLumoTarget)
            android.widget.Toast.makeText(this,"Circle to Search could not open its capture preview. Try again.",android.widget.Toast.LENGTH_LONG).show()
            return false
        }
        val capture = BitmapRepository.getScreenshot() ?: run { dismissHeldPreviewWindow(); return false }
        val preview = heldPreview
        val launchToken = java.util.UUID.randomUUID().toString()
        launchCaptureId = captureId; launchCaptureBitmap = capture; launchCapturePreview = preview
        captureLaunch.begin(launchToken, acknowledged = {
            finishTriggeredCapture(captureId, CaptureTriggerOutcome.OPENED)
        }, expired = {
            if (launchCaptureId == captureId && launchCaptureBitmap === capture) {
                if (captureId == captureSequence) { captureSequence++; capturePending.set(false) }
                // Retire this cover even if a tokenless snapshot replaced the bitmap.
                // Never close a replacement cover, bitmap, manager or navigation owner.
                if (preview != null && heldPreview === preview) dismissHeldPreviewWindow()
                if (BitmapRepository.getScreenshot() === capture) {
                    BitmapRepository.clear(); OverlayNavigation.closed()
                    homeSelectionRequestId?.let { HomeScreenSelection.cancel(it) }
                    if (triggeredCapture?.captureId != captureId) android.widget.Toast.makeText(this,
                        "Circle to Search couldn't open. Try again.", android.widget.Toast.LENGTH_LONG).show()
                }
                clearLaunchCapture()
                if (!destroyed && accessibilityConnected) scheduleOverlay()
                android.util.Log.w("RippleAccess", "Capture Activity did not acknowledge its launch; capture can retry")
            }
            finishTriggeredCapture(captureId, CaptureTriggerOutcome.FAILED)
        })
        val intent = com.plasticbuild.ripple.OverlayNavigation.intent(this, searchModeOverride)
        intent.putExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN, launchToken)
        if (previewVisible) intent.putExtra(com.plasticbuild.ripple.OverlayNavigation.EXTRA_VISIBLE_HOLD, true)
        homeLumoTarget?.let { intent.putExtra(com.plasticbuild.ripple.HomeScreenSelection.EXTRA_HOME_LUMO, it) }
        homeSelectionRequestId?.let { intent.putExtra(com.plasticbuild.ripple.HomeScreenSelection.EXTRA_REQUEST, it) }
        try { startActivity(intent) } catch (failure: RuntimeException) {
            if (captureLaunch.cancel(launchToken) && launchCaptureId == captureId && launchCaptureBitmap === capture) {
                clearLaunchCapture()
                if (preview != null && heldPreview === preview) dismissHeldPreviewWindow()
                if (BitmapRepository.getScreenshot() === capture) {
                    BitmapRepository.clear(); com.plasticbuild.ripple.OverlayNavigation.closed()
                }
            }
            throw failure
        }
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && trackingWindowVisibility()) scheduleCaptureVisibility()
    }

    override fun onInterrupt() {
        DebugDiagnostics.record(this, DiagnosticEvent.CTS_INTERRUPTED)
        screenshotDeadline.cancel(); captureSequence++; capturePending.set(false)
        cancelCaptureLaunch()
        pendingHeldGate?.cancel()
        pendingHeldGate = null
        com.plasticbuild.ripple.HomeScreenSelection.serviceStopped()
    }
    override fun onUnbind(intent: Intent?): Boolean {
        accessibilityConnected = false
        mainHandler.removeCallbacks(recoverDetachedActivation)
        wakeRecovery.cancel()
        screenshotDeadline.cancel(); captureSequence++; capturePending.set(false)
        cancelCaptureLaunch()
        pendingHeldGate?.cancel()
        pendingHeldGate = null
        com.plasticbuild.ripple.HomeScreenSelection.serviceStopped()
        clearActivationWindows()
        displays?.close(); displays = null
        mainHandler.removeCallbacks(rebuild)
        return super.onUnbind(intent)
    }

    companion object {
        var instance: RippleAccessibilityService? = null
            private set

        /** Settings reads this on the main thread; no recovery or window mutation is triggered. */
        internal fun activationHealth(): ActivationHealthSnapshot {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val service = instance ?: return ActivationHealthSnapshot()
            val connected = !service.destroyed && service.accessibilityConnected && service::configManager.isInitialized
            if (!connected) return ActivationHealthSnapshot()
            val config = service.configManager.getConfig()
            val active = OverlayRules.active(service)
            return ActivationHealthSnapshot(connected = true, configuredAreas = config.segments.size,
                matchingAreas = config.segments.count { OverlayRules.matches(service, active, it.targetScreen, it.targetOrientation) },
                attachedWindows = service.overlayViews.count { it.isAttachedToWindow },
                captureSuppressed = service.activationBlocked() || service.homeSelectionBubble != null,
                screenAvailable = ScreenSessionDismissal.captureAllowed(service), capturePending = service.capturePending.get())
        }
            
        private var isFlashlightOn = false // Simple static state tracking
        
        fun setCopyTextManager(manager: CopyTextOverlayManager?) {
            instance?.copyTextManager = manager
        }

        internal fun triggerCapture(owner: Any, complete: (CaptureTriggerOutcome) -> Unit): CaptureTriggerStatus =
            instance?.requestTriggeredCapture(owner, complete) ?: CaptureTriggerStatus.WAITING_FOR_SERVICE

        internal fun cancelTriggeredCapture(owner: Any) { instance?.cancelTriggeredCaptureOwner(owner) }

        internal fun acknowledgeCaptureLaunch(token: String): Boolean {
            val service = instance ?: return false
            if (!ownsCaptureLaunch(token)) return false
            return service.captureLaunch.acknowledge(token)
        }

        internal fun ownsCaptureLaunch(token: String): Boolean {
            val service = instance ?: return false
            return !service.destroyed && service.accessibilityConnected &&
                service.launchCaptureId == service.captureSequence && service.launchCaptureBitmap != null &&
                service.launchCaptureBitmap === BitmapRepository.getScreenshot() && service.captureLaunch.owns(token)
        }

        internal fun releaseCaptureLaunch(token: String) {
            val service = instance ?: return
            if (service.captureLaunch.cancel(token)) service.clearLaunchCapture()
        }

        /** A saved snapshot takes over without inheriting an older acknowledged launch/cover. */
        internal fun retireReplacedCaptureLaunch(capture: Bitmap) {
            val service = instance ?: return
            if (BitmapRepository.getScreenshot() !== capture || service.launchCaptureBitmap == null ||
                service.launchCaptureBitmap === capture) return
            val id = service.launchCaptureId
            val preview = service.launchCapturePreview
            service.captureLaunch.cancel(); service.clearLaunchCapture()
            if (preview != null && service.heldPreview === preview) service.dismissHeldPreviewWindow()
            if (id != null) service.finishTriggeredCapture(id, CaptureTriggerOutcome.FAILED)
        }

        /** Release only this capture's cover, including after its locked close clears the bitmap. */
        internal fun dismissCapturePreview(token: String?, capture: Bitmap?) {
            val service = instance ?: return
            if (capture == null) return
            if (token == null) {
                if (capture === BitmapRepository.getScreenshot() &&
                    (service.launchCaptureBitmap == null || service.launchCaptureBitmap === capture))
                    service.dismissHeldPreviewWindow()
            } else if (service.captureLaunch.owns(token) && service.launchCaptureBitmap === capture &&
                service.heldPreview === service.launchCapturePreview) service.dismissHeldPreviewWindow()
        }

        @JvmStatic fun setSettingsVisible(context: Context, visible: Boolean) {
            // Remember the requested transient state even before Android binds the service.
            SettingsSession.setPreview(context, visible)
            instance?.scheduleOverlay()
        }
        @JvmStatic fun setCaptureVisible(visible: Boolean) {
            val service = instance ?: return
            service.updateCaptureEvents()
            service.scheduleOverlay()
            if (!visible) service.scheduleCaptureVisibility()
        }

        /** Real capture content has drawn; remove its nonfocusable first-frame preview. */
        @JvmStatic @JvmOverloads fun dismissHeldPreview(token: String? = null) {
            val service = instance ?: return
            if (token == null || ownsCaptureLaunch(token)) service.dismissHeldPreviewWindow()
        }

        /** Called before launching an external result activity, so interception stops immediately. */
        @JvmStatic fun externalActivityChanged() {
            val service = instance ?: return
            val update = Runnable { service.applyExternalActivityState() }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) update.run()
            else service.mainHandler.post(update)
        }

    }

    override fun onCreate() {
        super.onCreate()
        DebugDiagnostics.record(this, DiagnosticEvent.CTS_CREATED)
        instance = this
        androidx.core.content.ContextCompat.registerReceiver(this, screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
        // configManager init moved to onServiceConnected or safe lazy? 
        // WindowManager is needed for views which happens in onServiceConnected mostly.
    }

    override fun onDestroy() {
        DebugDiagnostics.record(this, DiagnosticEvent.CTS_DESTROYED)
        destroyed = true
        accessibilityConnected = false
        wakeRecovery.cancel()
        captureSequence++
        screenshotDeadline.cancel(); capturePending.set(false)
        cancelCaptureLaunch()
        if (screenReceiverRegistered) { unregisterReceiver(screenReceiver); screenReceiverRegistered = false }
        activationGates.values.forEach { it.cancel() }; activationGates.clear()
        pendingHeldGate = null
        dismissHeldPreviewWindow()
        com.plasticbuild.ripple.HomeScreenSelection.serviceStopped()
        homeSelectionCapture?.let { mainHandler.removeCallbacks(it) }; homeSelectionCapture = null
        homeSelectionBubble?.close(); homeSelectionBubble = null
        if(instance === this) instance = null
        mainHandler.removeCallbacks(rebuild)
        mainHandler.removeCallbacks(recoverDetachedActivation)
        mainHandler.removeCallbacks(captureVisibility)
        displays?.close(); displays = null
        activationPreviews.close()
        navigationInsets.close()
        overlayPrefs.unregisterOnSharedPreferenceChangeListener(overlayPrefsListener)
        overlayViews.forEach { runCatching { windowManager?.removeViewImmediate(it) } }
        overlayViews.clear()
        copyTextManager = null
        super.onDestroy()
    }
}
