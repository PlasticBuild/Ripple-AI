package com.plasticbuild.ripple
import android.os.Handler
import android.os.Looper
import com.plasticbuild.ripple.RippleAccessibilityService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class ActivationHoldHandoffTest {
    @Test fun navigationHoldCapturesAtThresholdWithoutUsingLegacyTouchInjection() {
        val service=Robolectric.buildService(RippleAccessibilityService::class.java).get()
        val handler=Handler(Looper.getMainLooper())
        val handoff=ActivationHoldHandoff(service, handler)
        val gate=ActivationCaptureGate(handler)
        var captures=0
        var injectedSuccess:Boolean?=null
        handoff.finishHeldTouch { injectedSuccess=it }
        assertEquals(false,injectedSuccess)
        gate.down(true); gate.whenHoldReady { gate.capture(true) { captures++ } }
        shadowOf(Looper.getMainLooper()).idleFor(ActivationCaptureGate.LONG_HOLD_MS-1,TimeUnit.MILLISECONDS)
        assertEquals(0,captures); assertNull(shadowOf(service).nextStartedActivity)
        shadowOf(Looper.getMainLooper()).idleFor(1,TimeUnit.MILLISECONDS)
        assertEquals(1,captures); assertNull(shadowOf(service).nextStartedActivity)
        gate.up(); handoff.close(); shadowOf(Looper.getMainLooper()).idleFor(1,TimeUnit.SECONDS)
        assertEquals(1,captures)
    }
}
