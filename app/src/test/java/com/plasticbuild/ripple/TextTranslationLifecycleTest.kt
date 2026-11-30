package com.plasticbuild.ripple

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
class TextTranslationLifecycleTest {
    private fun panel()=TextTranslation.Panel(RuntimeEnvironment.getApplication(),"Merhaba dünya")

    @Test fun returningToCompletedSelectedTextKeepsTheAnswerWithoutAnotherWorker() {
        val panel=panel()
        panel.localAnswer="Hello world";panel.translated="Hello world"
        panel.pauseWork();panel.resumeWork()
        assertEquals("Hello world",panel.localAnswer)
        assertEquals("Hello world",panel.translated)
        assertNull(panel.worker)
    }
    @Test fun hiddenSelectedTranslationInterruptsAndWaitsForPriorWorkerToFinish() {
        val panel=panel();val entered=CountDownLatch(1);val interrupted=AtomicBoolean()
        val worker=Thread {
            entered.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { interrupted.set(true) }
        }
        panel.busy=true;panel.worker=worker;worker.start()
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        panel.pauseWork();worker.join(5000);assertTrue(interrupted.get())
        panel.resumeWork();assertSame(worker,panel.worker)
        panel.closed=true;panel.workerFinished(true)
        assertFalse(panel.busy);assertSame(worker,panel.worker)
    }
    @Test fun hiddenRetryCannotStartLanguageDetection() {
        val panel=panel()
        panel.pauseWork();panel.start()
        assertTrue(panel.resumePending);assertFalse(panel.busy);assertNull(panel.worker)
        panel.closed=true;panel.resumeWork();assertNull(panel.worker)
    }
}
