package com.plasticbuild.ripple

import android.graphics.Insets
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.view.WindowManager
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
class ActivationNavigationInsetsTest {
    private fun bottom(width: Int = 1080, height: Int = 2400) = WindowManager.LayoutParams().apply {
        val area = OverlayDefaults.bottomCenter(width, height, 3f)
        this.width = area[0]; this.height = area[1]; x = area[2]; y = area[3]
    }

    @Test fun buttonModeMovesTheWholeDefaultTargetAboveHomeWithoutShrinkingItsFortyDpHeight() {
        val params = bottom()
        ActivationNavigationInsets.avoidButtons(params, 1080, 2400, Insets.of(0, 0, 0, 144))
        assertEquals(384, params.width); assertEquals(120, params.height)
        assertEquals(540f, params.x + params.width / 2f, .5f)
        assertEquals(2256, params.y + params.height)
        assertTrue("Every physical button tap must be outside the activation window", params.y + params.height <= 2400 - 144)
    }

    @Test fun noNavigationReserveLeavesThePhysicalBottomTargetExactOnPhoneAndFoldableDisplays() {
        for ((width, height) in listOf(1080 to 2400, 2400 to 1080, 2160 to 1800, 1800 to 2160)) {
            val params = bottom(width, height)
            val before = listOf(params.x, params.y, params.width, params.height)
            ActivationNavigationInsets.avoidButtons(params, width, height, Insets.NONE)
            assertEquals(before, listOf(params.x, params.y, params.width, params.height))
            assertEquals(height, params.y + params.height)
        }
    }

    @Test fun gestureNavigationMovesTheFullTargetAboveTheLargerSystemBandOnPhoneFoldAndRotation() {
        val insets = WindowInsets.Builder()
            .setInsetsIgnoringVisibility(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 84))
            .setInsetsIgnoringVisibility(WindowInsets.Type.tappableElement(), Insets.NONE)
            .setInsets(WindowInsets.Type.mandatorySystemGestures(), Insets.of(0, 0, 0, 144))
            .build()
        assertEquals(Insets.NONE, ActivationNavigationInsets.buttonInsets(insets))
        val reserved = ActivationNavigationInsets.activationInsets(insets)
        assertEquals(Insets.of(0, 0, 0, 144), reserved)
        for ((width, height) in listOf(1080 to 2400, 2400 to 1080, 2160 to 1800, 1800 to 2160)) {
            val saved = bottom(width, height)
            val runtime = bottom(width, height)
            ActivationNavigationInsets.avoidButtons(runtime, width, height, reserved)
            assertEquals(saved.width, runtime.width); assertEquals(saved.height, runtime.height)
            assertEquals(saved.x, runtime.x)
            assertEquals(height - 144, runtime.y + runtime.height)
            assertEquals(height, saved.y + saved.height)
            val optedIn = bottom(width, height)
            ActivationNavigationInsets.avoidButtons(optedIn, width, height, reserved, true)
            assertEquals(listOf(saved.x, saved.y, saved.width, saved.height),
                listOf(optedIn.x, optedIn.y, optedIn.width, optedIn.height))
        }
    }

    @Test fun aShortSavedBottomTargetMovesWholeInsteadOfLeavingOnlyItsTopSliverTouchable() {
        // Signed r3 phone: only the upper part of this attached target launched CTS.
        val saved = Rect(251, 1858, 568, 1918)
        val params = WindowManager.LayoutParams().apply {
            x = saved.left; y = saved.top; width = saved.width(); height = saved.height()
        }
        val insets = WindowInsets.Builder()
            .setInsetsIgnoringVisibility(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 60))
            .setInsetsIgnoringVisibility(WindowInsets.Type.tappableElement(), Insets.NONE)
            .setInsets(WindowInsets.Type.mandatorySystemGestures(), Insets.of(0, 0, 0, 24))
            .build()
        ActivationNavigationInsets.avoidButtons(params, 820, 1918, ActivationNavigationInsets.activationInsets(insets))
        assertEquals(Rect(251, 1798, 568, 1858), Rect(params.x, params.y, params.x + params.width, params.y + params.height))
        assertEquals(60, params.height)
        assertEquals(Rect(251, 1858, 568, 1918), saved)
    }

    @Test fun explicitNavigationButtonOptInUsesTheRealBottomWithoutChangingSafeDefaultOrSavedGeometry() {
        for ((width,height) in listOf(1080 to 2400,1440 to 3120,2160 to 1800,1800 to 2160)) {
            val saved = bottom(width,height)
            val optedIn = bottom(width,height)
            val safeDefault = bottom(width,height)
            ActivationNavigationInsets.avoidButtons(optedIn,width,height,Insets.of(0,0,0,144),true)
            ActivationNavigationInsets.avoidButtons(safeDefault,width,height,Insets.of(0,0,0,144))
            assertEquals(height,optedIn.y+optedIn.height)
            assertEquals(listOf(saved.x,saved.y,saved.width,saved.height),
                listOf(optedIn.x,optedIn.y,optedIn.width,optedIn.height))
            assertEquals(height-144,safeDefault.y+safeDefault.height)
            assertEquals(height,saved.y+saved.height)
        }
    }

    @Test fun sideNavigationBarsLeaveNativeBackHomeAndRecentsOutsideCustomTargets() {
        for (left in listOf(false, true)) {
            val params = WindowManager.LayoutParams().apply { width = 180; height = 384; x = if (left) 0 else 2220; y = 348 }
            val inset = if (left) Insets.of(144, 0, 0, 0) else Insets.of(0, 0, 144, 0)
            ActivationNavigationInsets.avoidButtons(params, 2400, 1080, inset)
            assertEquals(180, params.width); assertEquals(384, params.height)
            assertEquals(348, params.y)
            assertEquals(if (left) 144 else 2076, params.x)
        }
    }

    @Test fun foldResizeAndRotationReserveTheCurrentStripAfterScalingSavedCoordinates() {
        for ((width, height) in listOf(1080 to 2400, 2400 to 1080, 2160 to 1800, 1800 to 2160)) {
            val params = bottom()
            ActivationDisplays.fit(params, 1080, 2400, width, height)
            val fittedHeight = params.height
            ActivationNavigationInsets.avoidButtons(params, width, height, Insets.of(0, 0, 0, 144))
            assertEquals(fittedHeight, params.height)
            assertEquals(height - 144, params.y + params.height)
            assertEquals(width / 2f, params.x + params.width / 2f, 1f)
        }
    }

    @Test fun onlyNavigationAndTappableIntersectionProtectsButtonsNotStatusImeOrGestures() {
        val navigation = Insets.of(0, 0, 0, 84)
        assertEquals(Insets.NONE, ActivationNavigationInsets.intersection(navigation, Insets.of(0, 72, 0, 0)))
        assertEquals(Insets.of(0, 0, 0, 84), ActivationNavigationInsets.intersection(navigation, Insets.of(0, 72, 0, 144)))
        val insets = WindowInsets.Builder()
            .setInsetsIgnoringVisibility(WindowInsets.Type.navigationBars(), navigation)
            .setInsetsIgnoringVisibility(WindowInsets.Type.tappableElement(), Insets.of(0, 72, 0, 0))
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 900))
            .setInsets(WindowInsets.Type.mandatorySystemGestures(), navigation)
            .build()
        assertEquals(Insets.NONE, ActivationNavigationInsets.buttonInsets(insets))
        assertEquals(navigation, ActivationNavigationInsets.activationInsets(insets))
    }

    @Test @Config(sdk = [29]) fun androidTenUsesPublicTappableInsetsAndIgnoresStatusBar() {
        @Suppress("DEPRECATION")
        val insets = WindowInsets.Builder().setSystemWindowInsets(Insets.of(0, 72, 0, 144))
            .setTappableElementInsets(Insets.of(0, 72, 0, 144)).build()
        assertEquals(Insets.of(0, 0, 0, 144), ActivationNavigationInsets.buttonInsets(insets))
    }

    @Test @Config(sdk = [29]) fun androidTenReservesGestureNavigationWithoutMovingTheTargetAboveTheKeyboard() {
        @Suppress("DEPRECATION")
        val insets = WindowInsets.Builder()
            .setSystemWindowInsets(Insets.of(0, 72, 0, 900))
            .setStableInsets(Insets.of(0, 72, 0, 84))
            .setTappableElementInsets(Insets.of(0, 72, 0, 0))
            .setMandatorySystemGestureInsets(Insets.of(0, 0, 0, 96))
            .build()
        assertEquals(Insets.NONE, ActivationNavigationInsets.buttonInsets(insets))
        assertEquals(Insets.of(0, 0, 0, 96), ActivationNavigationInsets.activationInsets(insets))
    }

    @Test fun aSavedPositionAwayFromButtonsAndItsDimensionsAreExact() {
        val params = WindowManager.LayoutParams().apply { width = 300; height = 100; x = 17; y = 2100 }
        ActivationNavigationInsets.avoidButtons(params, 1080, 2400, Insets.of(0, 0, 0, 144))
        assertEquals(listOf(17, 2100, 300, 100), listOf(params.x, params.y, params.width, params.height))
    }

    @Test fun anOversizedCustomTargetKeepsAllThreeNativeButtonsOutsideItsBounds() {
        val params = WindowManager.LayoutParams().apply { width = 1080; height = 2400; x = 0; y = 0 }
        ActivationNavigationInsets.avoidButtons(params, 1080, 2400, Insets.of(0, 0, 0, 144))
        assertEquals(Rect(0, 0, 1080, 2256), Rect(params.x, params.y, params.x + params.width, params.y + params.height))
    }

    @Test fun removingNavigationReserveRestoresSavedBottomGeometryAndConfiguredHoldNeedsNoRelease() {
        val saved = bottom()
        val runtime = bottom()
        ActivationNavigationInsets.avoidButtons(runtime, 1080, 2400, Insets.of(0, 0, 0, 144))
        assertEquals(2400, saved.y + saved.height)
        val gate = ActivationCaptureGate(Handler(Looper.getMainLooper()))
        var launches = 0
        gate.down(false) // The runtime window is entirely above navigation now.
        gate.whenHoldReady(OverlayLaunchDelay.DEFAULT_MS.toLong()) {
            gate.capture(true) { gate.afterHeldRelease { launches++ } }
        }
        shadowOf(Looper.getMainLooper()).idleFor(349, TimeUnit.MILLISECONDS)
        assertEquals(0, launches)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
        assertEquals(1, launches); assertTrue(gate.retainsTouch)
        gate.up()
        shadowOf(Looper.getMainLooper()).idleFor(1000, TimeUnit.MILLISECONDS)
        assertEquals(1, launches)
        val restoredRuntime = bottom()
        ActivationNavigationInsets.avoidButtons(restoredRuntime, 1080, 2400, Insets.NONE)
        assertEquals(listOf(saved.x, saved.y, saved.width, saved.height),
            listOf(restoredRuntime.x, restoredRuntime.y, restoredRuntime.width, restoredRuntime.height))
    }
}
