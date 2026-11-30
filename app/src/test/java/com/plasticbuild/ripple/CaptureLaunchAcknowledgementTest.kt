package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureLaunchAcknowledgementTest {
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun handoff() = CaptureLaunchAcknowledgement(Handler(Looper.getMainLooper()))

    @Test fun silentlyDeniedActivityExpiresOnceAndCannotClaimLate() {
        val handoff = handoff()
        var expired = 0
        handoff.begin("denied", { fail("No Activity arrived") }, { expired++ })
        advance(9_999); assertTrue(handoff.owns("denied")); assertEquals(0, expired)
        advance(1); assertEquals(1, expired); assertFalse(handoff.owns("denied"))
        assertFalse(handoff.acknowledge("denied")); advance(60_000); assertEquals(1, expired)
    }

    @Test fun matchingActivityClaimsOnceAndRecreationDoesNotReplayOrSpendTheImeBudget() {
        val handoff = handoff()
        var acknowledgements = 0
        handoff.begin("live", { acknowledgements++ }, { fail("Created Activity owns its own IME deadline") })
        advance(9_999); assertTrue(handoff.acknowledge("live"))
        advance(60_000); assertTrue(handoff.acknowledge("live"))
        assertEquals(1, acknowledgements)
        handoff.cancel("live"); assertFalse(handoff.acknowledge("live"))
    }

    @Test fun oldAcknowledgementAndOldCancellationCannotAffectANewerLaunch() {
        val handoff = handoff()
        var expired = 0
        handoff.begin("old", { fail("Superseded") }, { fail("Old deadline must be removed") })
        advance(1_000)
        handoff.begin("new", { fail("New Activity has not arrived") }, { expired++ })
        assertFalse(handoff.acknowledge("old")); assertFalse(handoff.cancel("old"))
        advance(9_000); assertEquals(0, expired); assertTrue(handoff.owns("new"))
        advance(1_000); assertEquals(1, expired)
    }

    @Test fun expiryRetiresBeforeCallbackSoItCannotClearAReentrantReplacement() {
        val handoff = handoff()
        var claims = 0
        handoff.begin("old", {}, {
            handoff.begin("replacement", { claims++ }, { fail("Replacement claimed") })
        })
        advance(10_000)
        assertFalse(handoff.owns("old")); assertTrue(handoff.acknowledge("replacement"))
        advance(60_000); assertEquals(1, claims)
    }
}
