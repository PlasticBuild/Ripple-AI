package com.plasticbuild.ripple

import android.os.Looper
import android.app.Activity
import android.os.PowerManager
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.graphics.Rect
import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/** Rebuild the actual service during its asynchronous touch-forwarding window. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ActivationTapForwardingTest {
    @Test fun acceptedNativeClickKeepsActivationTouchableWithoutTakingASyntheticLease() {
        withService { service,view ->
            var clicks=0
            val hit=ActivationNativeNavigation.Hit(Rect(0,0,100,100),AccessibilityService.GLOBAL_ACTION_HOME,
                AccessibilityNodeInfo.obtain(),{ clicks++;true },{ it.recycle() })
            try {
                forwardNative(service,view,hit)
                assertEquals(1,clicks);assertEquals(0,ReflectionHelpers.getField<Int>(service,"forwardingTaps"))
                assertTrue(shadowOf(service).globalActionsPerformed.isEmpty())
                assertEquals(0,(view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                val trace=ReflectionHelpers.getField<ActivationNativeNavigation>(service,"nativeNavigation").recentTimings().single()
                assertEquals("node-click",trace.route);assertTrue(trace.accepted)
                assertTrue(trace.callbackUptimeMs>=trace.upEventUptimeMs)
                assertTrue(trace.routeFinishedUptimeMs>=trace.routeStartedUptimeMs)
            }finally { hit.close() }
        }
    }

    @Test fun rejectedNativeClickUsesImmediateGlobalFallbackWithoutTakingASyntheticLease() {
        withService { service,view ->
            val hit=ActivationNativeNavigation.Hit(Rect(0,0,100,100),AccessibilityService.GLOBAL_ACTION_HOME,
                AccessibilityNodeInfo.obtain(),{ false },{ it.recycle() })
            try {
                forwardNative(service,view,hit)
                assertEquals(0,ReflectionHelpers.getField<Int>(service,"forwardingTaps"))
                assertEquals(0,(view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME),shadowOf(service).globalActionsPerformed)
                val trace=ReflectionHelpers.getField<ActivationNativeNavigation>(service,"nativeNavigation").recentTimings().single()
                assertEquals("global-action",trace.route);assertTrue(trace.accepted)
            }finally { hit.close() }
        }
    }
    @Test fun rebuildBeforeInjectedTapCannotMakeTheActivationWindowTouchable() {
        withService { service, view ->
            forward(service, view)
            assertUntouchable(view)
            assertEquals(1, ReflectionHelpers.getField<Int>(service, "forwardingTaps"))
            // This is the same rebuild used for prefs, insets and display changes.
            service.rebuildActivation()
            assertUntouchable(view)
            shadowOf(Looper.getMainLooper()).idleFor(99, TimeUnit.MILLISECONDS)
            service.rebuildActivation()
            assertUntouchable(view)
        }
    }

    @Test fun suppressedTapReleasesForwardingLeaseAndRebuildRestoresTouchability() {
        withService { service, view ->
            forward(service, view)
            // Simulate a capture beginning before the deferred reinjection.
            val capture = ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(service, "capturePending")
            capture.set(true)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(0, ReflectionHelpers.getField<Int>(service, "forwardingTaps"))
            capture.set(false)
            service.rebuildActivation()
            assertEquals(0, (view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            // A late watchdog cannot release the same lease a second time.
            shadowOf(Looper.getMainLooper()).idleFor(2_000, TimeUnit.MILLISECONDS)
            assertEquals(0, ReflectionHelpers.getField<Int>(service, "forwardingTaps"))
        }
    }

    @Test fun overlappingForwardingOperationsKeepRebuildUntouchableUntilBothAreReleased() {
        withService { service, view ->
            forward(service, view); forward(service, view)
            assertEquals(2, ReflectionHelpers.getField<Int>(service, "forwardingTaps"))
            service.rebuildActivation(); assertUntouchable(view)
            ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(service, "capturePending").set(true)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(0, ReflectionHelpers.getField<Int>(service, "forwardingTaps"))
        }
    }

    private fun assertUntouchable(view: View) = assertTrue(
        (view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)

    private fun forward(service: RippleAccessibilityService, view: View) {
        RippleAccessibilityService::class.java.getDeclaredMethod("propagateSingleTap",
            View::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Integer::class.java)
            .apply { isAccessible = true }.invoke(service, view, 20f, 20f, null)
    }
    private fun forwardNative(service:RippleAccessibilityService,view:View,hit:ActivationNativeNavigation.Hit) {
        val now=android.os.SystemClock.uptimeMillis()
        val event=MotionEvent.obtain(now-800,now,MotionEvent.ACTION_UP,20f,20f,0)
        try {
            RippleAccessibilityService::class.java.getDeclaredMethod("propagateSingleTap",
                View::class.java,MotionEvent::class.java,ActivationNativeNavigation.Hit::class.java)
                .apply { isAccessible=true }.invoke(service,view,event,hit)
        }finally { event.recycle() }
    }

    private fun withService(test: (RippleAccessibilityService, View) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        SettingsSession.setPreview(app, false)
        OverlayNavigation.closed()
        // Closing a capture intentionally suppresses new activation for 400ms.
        // Begin this forwarding fixture only after that production guard expires.
        shadowOf(Looper.getMainLooper()).idleFor(401, TimeUnit.MILLISECONDS)
        val service = Robolectric.buildService(RippleAccessibilityService::class.java).get()
        val realManager = app.getSystemService(WindowManager::class.java)
        val manager = Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) { _, method, args ->
            when (method.name) {
                "addView", "updateViewLayout" -> { (args!![0] as View).layoutParams = args[1] as WindowManager.LayoutParams; null }
                "removeView", "removeViewImmediate" -> null
                else -> method.invoke(realManager, *(args ?: emptyArray()))
            }
        } as WindowManager
        ReflectionHelpers.setField(service, "windowManager", manager)
        val configuration = OverlayConfigurationManager(service)
        val segment = configuration.newSegment()
        configuration.saveConfig(OverlayConfig(segments = listOf(segment)))
        ReflectionHelpers.setField(service, "configManager", configuration)
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val view = host.get().window.decorView.apply {
            // Production activation is a plain View. This attached fixture is a
            // DecorView: changing its background also updates the Activity's
            // PhoneWindow format and reapplies its unrelated window attributes.
            // Finish that work before installing the synthetic overlay params,
            // so updateOverlay's background=null cannot overwrite our flags.
            background = null
            // The two-int WindowManager constructor means (type, flags), not
            // (width, height); using it would accidentally set NOT_TOUCHABLE.
            layoutParams = WindowManager.LayoutParams().apply {
                width = segment.width; height = segment.height; x = segment.xOffset; y = segment.yOffset
            }
        }
        service.activationViews().add(view)
        ReflectionHelpers.getField<MutableMap<View, ActivationCaptureGate>>(service, "activationGates")[view] = ActivationCaptureGate(android.os.Handler(Looper.getMainLooper()))
        try {
            assertTrue("Use a real attached window so Android's touch-forwarding guard is exercised", view.isAttachedToWindow)
            assertNull("The Activity decor must not reapply its own flags during an overlay rebuild", view.background)
            assertEquals(0, (view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "destroyed"))
            assertFalse(ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(service, "capturePending").get())
            assertFalse(OverlayNavigation.blocksActivation())
            assertFalse(ExternalActivityGuard.blocksActivation)
            test(service, view)
        } finally {
            ReflectionHelpers.setField(service, "destroyed", true)
            shadowOf(Looper.getMainLooper()).idleFor(2_500, TimeUnit.MILLISECONDS)
            service.activationViews().clear()
            host.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
    }
}
