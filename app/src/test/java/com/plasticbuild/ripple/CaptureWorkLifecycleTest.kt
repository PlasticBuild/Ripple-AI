package com.plasticbuild.ripple

import android.app.Activity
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class CaptureWorkLifecycleTest {
    class Host : Activity() {
        var changing = false
        override fun isChangingConfigurations() = changing
    }
    private val app get() = RuntimeEnvironment.getApplication()
    private var pauses=0
    private var resumes=0
    @Before fun setup() {
        CaptureWorkLifecycle.resetForTest();ExternalActivityGuard.resetForTest()
        Shadows.shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
    }
    @After fun cleanup() { CaptureWorkLifecycle.resetForTest();ExternalActivityGuard.resetForTest() }
    private fun settle() = Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
    private fun observe(host:Activity) = CaptureWorkLifecycle.observe(host,Runnable{pauses++},Runnable{resumes++})

    @Test fun closingPausedLeaseCannotRestartTheOldTranslationOnReturn() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        val lease=observe(host.get())
        host.start().resume()
        host.pause().stop();settle();assertEquals(1,pauses)
        lease.close();lease.close()
        host.restart().start().resume();settle()
        assertEquals("closed translation resumed after returning to Ripple",0,resumes)
        host.pause().stop().destroy();settle();assertEquals(1,pauses)
    }

    @Test fun closeDuringDispatchSkipsLaterReleasedCapture() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        lateinit var late:java.io.Closeable
        val first=CaptureWorkLifecycle.observe(host.get(),Runnable { late.close() },Runnable {})
        late=observe(host.get())
        host.start().resume()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF));settle()
        assertEquals("a closed capture received a stale pause",0,pauses)
        first.close();host.pause().stop().destroy()
    }

    @Test fun leasesWithSameCallbacksAreIndependent() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        val pause=Runnable { pauses++ }
        val resume=Runnable { resumes++ }
        val first=CaptureWorkLifecycle.observe(host.get(),pause,resume)
        val second=CaptureWorkLifecycle.observe(host.get(),pause,resume)
        host.start().resume();first.close()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF));settle();assertEquals(1,pauses)
        second.close()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON));settle();assertEquals(0,resumes)
        host.pause().stop().destroy()
    }

    @Test fun turningOnLockedDisplayDoesNotRestartPendingCopyOrTranslation() {
        val lock=Shadows.shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        val host=Robolectric.buildActivity(Host::class.java).create()
        val lease=observe(host.get())
        host.start().resume()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF));settle();assertEquals(1,pauses)
        lock.setKeyguardLocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON));settle()
        assertEquals(0,resumes)
        lock.setKeyguardLocked(false);lock.setIsDeviceLocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT));settle()
        assertEquals(0,resumes)
        lock.setIsDeviceLocked(false)
        repeat(2) { app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT));settle() }
        assertEquals(1,resumes)
        lease.close();host.pause().stop().destroy()
    }

    @Test fun firstObservationWhileLockedPausesBeforeWorkCanBegin() {
        val lock=Shadows.shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        val host=Robolectric.buildActivity(Host::class.java).create()
        lock.setIsDeviceLocked(true)
        val lease=observe(host.get())
        assertEquals(1,pauses)
        lease.close();lock.setIsDeviceLocked(false)
        host.start().resume();settle();assertEquals(0,resumes)
        host.pause().stop().destroy()
    }

    @Test fun homePausesAndReturnResumesExactlyOnce() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        val lease=observe(host.get());host.start().resume();settle()
        assertEquals(0,pauses)
        host.pause().stop();settle();settle();assertEquals(1,pauses)
        host.restart().start().resume();settle();assertEquals(1,resumes)
        lease.close();host.pause().stop().destroy();settle();assertEquals(1,pauses)
    }
    @Test fun openingTranslateActivityDoesNotPauseTheSharedCapture() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        observe(host.get());host.start().resume()
        host.pause().stop()
        val translation=Robolectric.buildActivity(Host::class.java).create().start().resume()
        settle();assertEquals(0,pauses)
        translation.pause().stop();host.restart().start().resume();settle()
        assertEquals(0,pauses);assertEquals(0,resumes)
    }
    @Test fun rotationKeepsThePendingScanAndTranslationWorker() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        observe(host.get());host.start().resume();host.get().changing=true
        host.pause().stop();settle();assertEquals(0,pauses)
        Robolectric.buildActivity(Host::class.java).create().start().resume();settle()
        assertEquals(0,pauses)
    }
    @Test fun pickerIsContinuousUseButEndingItsLeaseWhileHiddenPauses() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        observe(host.get());host.start().resume()
        val guard=ExternalActivityGuard.begin(host.get())
        host.pause().stop();settle();assertEquals(0,pauses)
        ExternalActivityGuard.finish(app,guard);settle();assertEquals(1,pauses)
    }
    @Test fun screenOffInterruptsEvenIfActivityStopHasNotArrived() {
        val host=Robolectric.buildActivity(Host::class.java).create()
        observe(host.get());host.start().resume()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF));settle();assertEquals(1,pauses)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON));settle();assertEquals(1,resumes)
    }
    @Test fun lateComposePreparationCannotReattachOrRestartAReleasedCapture() {
        val host = Robolectric.buildActivity(Host::class.java).create()
        val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        val manager = com.plasticbuild.ripple.ui.components.CopyTextOverlayManager(host.get(), bitmap, localOnly = true)
        try {
            manager.release()
            // A composition created for the preceding capture can finish after
            // its Activity released it. It must not register another observer.
            manager.prepareText()
            host.start().resume(); settle()
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); settle()
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON)); settle()
            manager.prepareText()
            manager.release()
        } finally {
            manager.release(); host.pause().stop().destroy(); bitmap.recycle()
        }
    }
}
