package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class OverlayLaunchDelayTest {
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun savedDelayIsSharedAndExistingInstallsKeepTheirThreshold() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        assertEquals(350, OverlayLaunchDelay.read(context))
        OverlayLaunchDelay.save(context, 1200)
        assertEquals(1200, OverlayLaunchDelay.read(context.applicationContext))
        OverlayLaunchDelay.save(context, 1800)
        assertEquals(1800, OverlayLaunchDelay.read(context.applicationContext))
        OverlayLaunchDelay.save(context, -1)
        assertEquals(200, OverlayLaunchDelay.read(context))
        OverlayLaunchDelay.save(context, 999999)
        assertEquals(2000, OverlayLaunchDelay.read(context))
    }

    @Test fun invalidStoredTypeFallsBackToNewDefault() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("circle_custom", 0).edit()
            .putString("overlay_long_press_delay_ms", "old invalid value").commit()
        assertEquals(350, OverlayLaunchDelay.read(context))
    }

    @Test fun shorterAndLongerDelaysFireOnceWhileFingerIsDown() {
        for (duration in listOf(200L, 350L, 800L, 2000L)) {
            val gate = ActivationCaptureGate(Handler(Looper.getMainLooper()))
            var count = 0
            gate.down(true)
            gate.whenHoldReady(duration) { gate.capture(true) { count++ } }
            idle(duration - 1); assertEquals(0, count)
            idle(1); assertEquals(1, count); assertTrue(gate.retainsTouch)
            idle(3000); assertEquals(1, count)
            gate.up(); idle(1000); assertEquals(1, count)
            gate.cancel()
        }
    }

    @Test fun releasingOrDriftingBeforeCustomThresholdCancelsLaunch() {
        val gate = ActivationCaptureGate(Handler(Looper.getMainLooper()))
        var count = 0
        gate.down(false); gate.whenHoldReady(2000) { count++ }
        idle(1999); gate.up(); idle(2000); assertEquals(0, count)
        gate.down(false); gate.whenHoldReady(500) { count++ }
        idle(499); gate.cancelHold(); idle(1000); assertEquals(0, count)
    }
}
