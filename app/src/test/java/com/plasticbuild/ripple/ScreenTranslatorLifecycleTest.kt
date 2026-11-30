package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class ScreenTranslatorLifecycleTest {
    private val sessions=mutableListOf<ScreenTranslator.Session>()
    private fun session()=ScreenTranslator.Session(RuntimeEnvironment.getApplication(),Bitmap.createBitmap(100,100,Bitmap.Config.ARGB_8888),Runnable{}).also{sessions.add(it)}
    @After fun cleanup() { sessions.forEach{it.close()} }

    @Test fun completedTranslationAndRecognizedGeometrySurviveHiddenReturn() {
        val session=session()
        val region=ScreenTranslator.Region(Rect(10,15,85,30),"Merhaba dünya").apply { translated="Hello world" }
        val results=arrayListOf(region)
        session.localResults=results;session.recognized=results
        session.pauseWork();session.resumeWork()
        assertSame(results,session.localResults);assertSame(results,session.recognized)
        assertNull(session.worker);assertFalse(session.busy)
    }
    @Test fun hiddenTranslationInterruptsItsWorkerAndDoesNotRestartBeforeItFinishes() {
        val session=session()
        val entered=CountDownLatch(1)
        val interrupted=AtomicBoolean()
        val worker=Thread {
            entered.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { interrupted.set(true) }
        }
        session.busy=true;session.worker=worker;worker.start()
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        session.pauseWork();worker.join(5000)
        assertTrue(interrupted.get());assertTrue(session.resumePending)
        session.resumeWork()
        assertSame(worker,session.worker) // The old finally callback still owns completion.
        session.close();session.workerFinished(true)
        assertSame(worker,session.worker);assertFalse(session.busy)
    }
    @Test fun startingWhileHiddenWaitsWithoutLaunchingRecognition() {
        val session=session()
        session.pauseWork();session.start()
        assertFalse(session.busy);assertNull(session.worker);assertTrue(session.resumePending)
        session.close();session.resumeWork()
        assertNull(session.worker)
    }
}
