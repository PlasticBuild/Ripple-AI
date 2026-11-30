package com.plasticbuild.ripple

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.data.BitmapRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenOffActivationTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun screenOffCancelsHeldThresholdSoUnlockCannotLaunchOldCapture() {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val service = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val gate = ActivationCaptureGate(Handler(Looper.getMainLooper()))
        var launched = 0
        val gates = ReflectionHelpers.getField<MutableMap<View, ActivationCaptureGate>>(service.get(), "activationGates")
        gates[View(service.get())] = gate
        gate.down(true); gate.whenHoldReady { gate.capture(true) { launched++ } }
        try {
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); shadowOf(Looper.getMainLooper()).idle()
            shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
            app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idleFor(3_000, TimeUnit.MILLISECONDS)
            gate.up(); shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(0, launched); assertFalse(gate.capturedHoldValid)
        } finally { service.destroy() }
    }

    @Test fun screenOffCancelsDelayedHeldHandoverAndInvalidatesPendingScreenshotOwnership() {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val service = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val gate = ActivationCaptureGate(Handler(Looper.getMainLooper()))
        var launched = 0
        val gates = ReflectionHelpers.getField<MutableMap<View, ActivationCaptureGate>>(service.get(), "activationGates")
        gates[View(service.get())] = gate
        gate.down(true); gate.capture(true) { }; gate.afterHeldRelease { launched++ }; gate.up()
        ReflectionHelpers.setField(service.get(), "pendingHeldGate", gate)
        ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(service.get(), "capturePending").set(true)
        val oldCapture = ReflectionHelpers.getField<Long>(service.get(), "captureSequence")
        val image = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
        BitmapRepository.setScreenshot(image)
        try {
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); shadowOf(Looper.getMainLooper()).idle()
            assertNotEquals(oldCapture, ReflectionHelpers.getField<Long>(service.get(), "captureSequence"))
            assertFalse(ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicBoolean>(service.get(), "capturePending").get())
            assertNull(BitmapRepository.getScreenshot())
            assertFalse(gate.capturedHoldValid); assertFalse(OverlayNavigation.trackingVisibility)
            shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
            app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT)); shadowOf(Looper.getMainLooper()).idleFor(1_000, TimeUnit.MILLISECONDS)
            assertEquals(0, launched)
        } finally { BitmapRepository.clear(); image.recycle(); service.destroy() }
    }
}
