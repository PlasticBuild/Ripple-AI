package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ScreenSessionDismissalTest {
    class Host : Activity() {
        var finishes = 0
        var taskMoves = 0
        override fun finish() { finishes++; super.finish() }
        override fun moveTaskToBack(nonRoot: Boolean): Boolean { taskMoves++; return true }
    }
    private val app get() = RuntimeEnvironment.getApplication()
    private val leases = mutableListOf<ScreenSessionDismissal>()
    private val power get() = shadowOf(app.getSystemService(PowerManager::class.java))
    private val keyguard get() = shadowOf(app.getSystemService(KeyguardManager::class.java))
    @Before fun setup() { power.setIsInteractive(true); keyguard.setIsDeviceLocked(false); keyguard.setKeyguardLocked(false) }
    @After fun cleanup() { leases.forEach { it.close() }; leases.clear() }
    private fun guard(host: Host, allowLocked: Boolean = false) =
        ScreenSessionDismissal(host, Runnable { OverlayNavigation.close(host) }, allowLocked).also(leases::add)
    private fun broadcast(action: String) { app.sendBroadcast(Intent(action)); shadowOf(Looper.getMainLooper()).idle() }
    private fun host() = Robolectric.buildActivity(Host::class.java).create().start().resume().get()

    @Test fun turningScreenOffClosesCaptureWithoutMovingOrClosingTheSourceTask() {
        val source = host(); val overlay = host(); val session = guard(overlay)
        assertTrue(session.check())
        power.setIsInteractive(false); broadcast(Intent.ACTION_SCREEN_OFF)
        assertEquals(1, overlay.finishes); assertTrue(overlay.isFinishing)
        assertEquals(0, source.finishes); assertEquals(0, source.taskMoves + overlay.taskMoves)
        power.setIsInteractive(true); broadcast(Intent.ACTION_SCREEN_ON); broadcast(Intent.ACTION_USER_PRESENT)
        assertFalse(session.check()); assertEquals(1, overlay.finishes)
    }

    @Test fun screenOffDismissesBackgroundCaptureAndItsTranslationChild() {
        val capture = host(); val child = host()
        guard(capture); guard(child)
        // Capture can be hidden behind a picker/browser/translation and must still retire.
        power.setIsInteractive(false); broadcast(Intent.ACTION_SCREEN_OFF)
        assertEquals(1, capture.finishes); assertEquals(1, child.finishes)
    }

    @Test fun lifecycleCheckClosesSessionIfLockBroadcastWasMissed() {
        val overlay = host(); val session = guard(overlay)
        keyguard.setIsDeviceLocked(true)
        assertFalse(session.check()); assertEquals(1, overlay.finishes)
    }

    @Test fun swipeOnlyKeyguardAlsoClosesAnExistingCapture() {
        val overlay = host(); val session = guard(overlay)
        keyguard.setKeyguardLocked(true)
        assertFalse(session.check()); assertEquals(1, overlay.finishes)
    }

    @Test fun captureOpenedWhileScreenAlreadyOffOrLockedNeverStarts() {
        power.setIsInteractive(false)
        val off = host(); assertFalse(guard(off).check())
        power.setIsInteractive(true); keyguard.setIsDeviceLocked(true)
        val locked = host(); assertFalse(guard(locked).check())
        assertEquals(1, off.finishes); assertEquals(1, locked.finishes)
    }

    @Test fun explicitLockScreenAssistantCanOpenButAnotherScreenOffEndsIt() {
        keyguard.setIsDeviceLocked(true)
        val assistant = host(); val session = guard(assistant, allowLocked = true)
        assertTrue(session.check()); assertEquals(0, assistant.finishes)
        power.setIsInteractive(false); broadcast(Intent.ACTION_SCREEN_OFF)
        assertFalse(session.check()); assertEquals(1, assistant.finishes)
    }

    @Test fun assistantLaunchedLockedCannotSurviveUnlockThenRelock() {
        keyguard.setIsDeviceLocked(true)
        val assistant = host(); val session = guard(assistant, allowLocked = true)
        assertTrue(session.check())
        keyguard.setIsDeviceLocked(false); broadcast(Intent.ACTION_USER_PRESENT)
        keyguard.setIsDeviceLocked(true)
        assertFalse(session.check()); assertEquals(1, assistant.finishes)
    }

    @Test fun unregisteredOldSessionCannotCloseItsReplacement() {
        val old = host(); val oldGuard = guard(old); oldGuard.close(); oldGuard.close()
        val current = host(); guard(current)
        broadcast(Intent.ACTION_SCREEN_OFF)
        assertEquals(0, old.finishes); assertEquals(1, current.finishes)
    }
}
