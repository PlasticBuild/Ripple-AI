package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.TaskCompletionSource
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class TranslationTaskLifetimeTest {
    private fun pending(downloads: TranslationEngine.PackDownloads): Int =
        (downloads.javaClass.getDeclaredField("pending").apply { isAccessible = true }.get(downloads) as Map<*, *>).size

    @Test fun pausedDownloadRetriesJoinOneTaskAndOnlyRetainItsOwner() {
        val downloads = TranslationEngine.PackDownloads()
        val task = TaskCompletionSource<Void>()
        var ownerClosed = 0
        var waiterClosed = 0
        val owner = TranslationEngine.TaskLease(null) { ownerClosed++ }
        val first = downloads.joinOrStart("es", "en", owner) { task.task }
        owner.close()
        repeat(3) {
            val retry = TranslationEngine.TaskLease(null) { waiterClosed++ }
            assertSame(first, downloads.joinOrStart("ES", "en", retry) { error("duplicate download") })
            retry.close()
        }
        assertEquals(3, waiterClosed)
        assertEquals(0, ownerClosed)
        assertEquals(1, pending(downloads))
        task.setResult(null)
        assertEquals(1, ownerClosed)
        assertEquals(0, pending(downloads))
    }

    @Test fun failedDownloadCannotRetireAReplacementStartedDuringCompletion() {
        val downloads = TranslationEngine.PackDownloads()
        val old = TaskCompletionSource<Void>()
        val replacement = TaskCompletionSource<Void>()
        val second = TranslationEngine.TaskLease(null) {}
        val first = TranslationEngine.TaskLease(null) {
            downloads.joinOrStart("es", "en", second) { replacement.task }
        }
        downloads.joinOrStart("es", "en", first) { old.task }
        first.close()
        old.setException(IOException("No existing model file"))
        assertSame(replacement.task, downloads.joinOrStart("es", "en", second) { error("replacement lost") })
        second.close()
        replacement.setResult(null)
        assertEquals(0, pending(downloads))
    }

    @Test fun cancelledOrImmediatelyCompletedPacksLeaveOtherLanguagesAlone() {
        val downloads = TranslationEngine.PackDownloads()
        val cancellation = CancellationTokenSource()
        val spanish = TaskCompletionSource<Void>(cancellation.token)
        val french = TaskCompletionSource<Void>()
        val ready = TaskCompletionSource<Void>().apply { setResult(null) }
        val lease = TranslationEngine.TaskLease(null) {}
        downloads.joinOrStart("es", "en", lease) { spanish.task }
        downloads.joinOrStart("fr", "en", lease) { french.task }
        cancellation.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, pending(downloads))
        assertSame(ready.task, downloads.joinOrStart("es", "en", lease) { ready.task })
        assertSame(french.task, downloads.joinOrStart("fr", "en", lease) { error("unrelated task lost") })
        assertEquals(1, pending(downloads))
        french.setResult(null)
        lease.close()
        assertEquals(0, pending(downloads))
    }

    @Test fun slowPackUpdatesStatusAndCompletesTheSameTask() {
        val messages = mutableListOf<String>()
        val model = TaskCompletionSource<Void>()
        val worker = java.util.concurrent.FutureTask {
            TranslationEngine.awaitPack(model.task, "Spanish to English", { message ->
                messages.add(message)
                if (messages.size == 2) model.setResult(null)
            }, 10, 20, 1000)
        }
        Thread(worker).start()
        worker.get(5, TimeUnit.SECONDS)
        assertEquals(2, messages.size)
        assertTrue(messages.all { it.contains("Spanish to English") })
        assertTrue(model.task.isSuccessful)
    }

    @Test fun readyPackReturnsWithoutSlowMessagesAndFailedPackDoesNotWaitAgain() {
        val ready = TaskCompletionSource<Void>().apply { setResult(null) }
        val failed = TaskCompletionSource<Void>().apply { setException(IOException("No connection")) }
        val worker = java.util.concurrent.FutureTask {
            TranslationEngine.awaitPack(ready.task, "Spanish", { fail(it) }, 100, 200, 300)
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                TranslationEngine.awaitPack(failed.task, "Spanish", { fail(it) }, 100, 200, 300)
            }
            assertEquals("No connection", error.cause?.message)
        }
        Thread(worker).start()
        worker.get(5, TimeUnit.SECONDS)
    }

    @Test fun pausedModelReturnsActionableFailureWithoutCancelingTheDownload() {
        val model = TaskCompletionSource<Void>()
        val worker = java.util.concurrent.FutureTask {
            val error = assertThrows(IOException::class.java) {
                TranslationEngine.awaitPack(model.task, "Spanish", { fail(it) }, 10, 100, 300_000) { "Waiting for Wi-Fi" }
            }
            assertEquals("Waiting for Wi-Fi", error.message)
        }
        Thread(worker).start()
        worker.get(5, TimeUnit.SECONDS)
        assertFalse(model.task.isComplete)
        model.setResult(null)
        assertTrue(model.task.isSuccessful)
    }

    @Test fun downloadHintIgnoresOtherLanguagesAppsAndWebsites() {
        val pack = "https://redirector.gvt1.com/edgedl/translate/offline/v5/high/r29/en_es.zip"
        fun matches(path: String) = TranslationEngine.matchesPack(android.net.Uri.parse(path), "es", "en")
        assertTrue(matches(pack))
        assertFalse(matches(pack.replace("en_es", "en_fr")))
        assertFalse(matches(pack.replace("gvt1.com", "example.com")))
        assertFalse(matches(pack.replace("translate/offline", "not-a-pack")))
    }

    @Test fun slowPackDoesNotAbortAWorkingTransfer() {
        val running = android.app.DownloadManager.STATUS_RUNNING
        val waiting = android.app.DownloadManager.STATUS_PAUSED
        val retry = android.app.DownloadManager.PAUSED_WAITING_TO_RETRY
        assertNull(TranslationEngine.waitingHint(running, 0, 0L, false))
        assertNull(TranslationEngine.waitingHint(running, 0, 512L, true))
        assertNull(TranslationEngine.waitingHint(waiting, retry, 512L, true))
        assertNotNull(TranslationEngine.waitingHint(waiting, retry, 0L, false))
        assertNotNull(TranslationEngine.waitingHint(running, 0, 0L, true))
        assertNotNull(TranslationEngine.waitingHint(android.app.DownloadManager.STATUS_PENDING, 0, 0L, true))
    }

    @Test fun missingFileGivesAnActionablePackMessageWithoutExposingSdkDetails() {
        val nested = java.util.concurrent.ExecutionException(IOException("No existing model file"))
        val text = TranslationEngine.failure("Offline model preparation", nested)
        assertTrue(text.contains("Language packs"))
        assertFalse(text.contains("model file"))
        assertEquals("Screen recognition: Read failed", TranslationEngine.failure("Screen recognition", IOException("Read failed")))
    }

    private fun retained(lease: TranslationEngine.TaskLease): Any? = lease.javaClass
        .getDeclaredField("retained").apply { isAccessible = true }.get(lease)

    @Test fun cancelledAwaitCannotReleaseClientOrInputBeforeTheActualTask() {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val task = TaskCompletionSource<String>(); val closes = AtomicInteger()
        val lease = TranslationEngine.TaskLease(image, Runnable { closes.incrementAndGet() })
        try {
            lease.track(task.task); lease.close()
            assertEquals(0, closes.get()); assertSame(image, retained(lease)); assertFalse(image.isRecycled)
            task.setResult("late SDK result")
            assertEquals(1, closes.get()); assertNull(retained(lease)); assertFalse(image.isRecycled)
            lease.close(); assertEquals(1, closes.get())
        } finally { task.trySetResult("retired"); lease.close(); image.recycle() }
    }

    @Test fun actualTaskCompletionStillWaitsForTheCallerParseScope() {
        val input = Any(); val task = TaskCompletionSource<String>(); var closes = 0
        val lease = TranslationEngine.TaskLease(input, Runnable { closes++ })
        lease.track(task.task); task.setResult("good result")
        assertEquals(0, closes); assertSame(input, retained(lease))
        lease.close()
        assertEquals(1, closes); assertNull(retained(lease))
    }

    @Test fun successfulFailedAndCancelledTasksAllRetireBeforeClientClose() {
        val success = TaskCompletionSource<String>(); val failure = TaskCompletionSource<String>()
        val cancellation = CancellationTokenSource()
        val cancelled = TaskCompletionSource<String>(cancellation.token)
        var closes = 0
        val lease = TranslationEngine.TaskLease(Any(), Runnable { closes++ })
        lease.track(success.task); lease.track(failure.task); lease.track(cancelled.task); lease.close()
        success.setResult("usable"); failure.setException(IOException("synthetic failure"))
        assertEquals(0, closes)
        cancellation.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, closes); lease.close(); assertEquals(1, closes)
    }

    @Test fun interruptedBlockingWorkerKeepsOwnershipUntilRealRetirement() {
        val task = TaskCompletionSource<String>(); val entered = CountDownLatch(1); val done = CountDownLatch(1)
        val interruptedAfter = AtomicBoolean(); val closes = AtomicInteger()
        val lease = TranslationEngine.TaskLease(Any(), Runnable { closes.incrementAndGet() })
        lease.track(task.task)
        val worker = Thread {
            Thread.currentThread().interrupt(); entered.countDown()
            try { lease.closeAndAwait(); interruptedAfter.set(Thread.currentThread().isInterrupted) }
            finally { done.countDown() }
        }
        try {
            worker.start(); assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(done.await(30, TimeUnit.MILLISECONDS)); assertEquals(0, closes.get())
            task.setResult("done")
            assertTrue(done.await(5, TimeUnit.SECONDS)); worker.join(5000)
            assertFalse(worker.isAlive); assertEquals(1, closes.get()); assertTrue(interruptedAfter.get())
        } finally { task.trySetResult("cleanup"); worker.join(5000); lease.close() }
    }

    @Test fun exactTextAndLanguagePairRepeatUsesOnlyItsOwnMemoizedResult() {
        val memo = TranslationMemo(2); var detections = 0
        assertEquals("tr", memo.language("same frozen text") { detections++; "tr" })
        assertEquals("tr", memo.language("same frozen text") { detections++; "wrong" })
        memo.rememberTranslation("tr", "en", "same frozen text", "accepted result")
        assertEquals("accepted result", memo.translation("tr", "en", "same frozen text"))
        assertNull(memo.translation("tr", "fr", "same frozen text")); assertEquals(1, detections)
        memo.clear(); assertNull(memo.translation("tr", "en", "same frozen text"))
    }

    @Test fun completedClosedSessionReleasesOnlyItsOwnWorkerCache() {
        val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val session = ScreenTranslator.Session(RuntimeEnvironment.getApplication(), image, Runnable {})
        val region = ScreenTranslator.Region(Rect(1, 1, 20, 20), "original")
        val cached = arrayListOf(region)
        try {
            session.recognized = cached; session.memo.rememberTranslation("tr", "en", "original", "good")
            session.pauseWork(); session.resumeWork()
            assertSame(cached, session.recognized)
            session.close()
            assertNull(session.recognized); assertNull(session.memo.translation("tr", "en", "original"))
            assertEquals("original", region.original); assertEquals(1, cached.size); assertFalse(image.isRecycled)
        } finally { session.close(); image.recycle() }
    }

    @Test fun busyClosedSessionKeepsWorkerCacheUntilItsRetirementCallback() {
        val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val session = ScreenTranslator.Session(RuntimeEnvironment.getApplication(), image, Runnable {})
        val cached = arrayListOf(ScreenTranslator.Region(Rect(1, 1, 20, 20), "original"))
        val entered = CountDownLatch(1); val retire = CountDownLatch(1)
        val worker = Thread {
            entered.countDown()
            try { while (retire.count > 0) try { retire.await() } catch (_: InterruptedException) { } }
            finally { session.markWorkerRetired() }
        }
        try {
            session.worker = worker; session.busy = true; session.recognized = cached
            session.markWorkerStarted()
            worker.start(); assertTrue(entered.await(5, TimeUnit.SECONDS)); session.close()
            assertSame(cached, session.recognized)
            retire.countDown(); worker.join(5000); assertFalse(worker.isAlive)
            session.workerFinished(true)
            assertFalse(session.busy); assertNull(session.recognized); assertFalse(image.isRecycled)
        } finally { retire.countDown(); worker.join(5000); session.busy = false; session.close(); image.recycle() }
    }

    @Test fun closeAfterWorkerExitCannotLoseCleanupWithItsQueuedUiCallback() {
        val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val session = ScreenTranslator.Session(RuntimeEnvironment.getApplication(), image, Runnable {})
        try {
            val worker = Thread { session.markWorkerRetired() }
            session.markWorkerStarted()
            worker.start(); worker.join(5000)
            session.worker = worker; session.busy = true
            session.recognized = arrayListOf(ScreenTranslator.Region(Rect(1, 1, 20, 20), "original"))
            session.close()
            assertNull(session.recognized); assertFalse(image.isRecycled)
        } finally { session.close(); image.recycle() }
    }

    @Test fun realRetirementCannotLoseCleanupWhenCloseRemovesItsUiCallback() {
        val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val session = ScreenTranslator.Session(RuntimeEnvironment.getApplication(), image, Runnable {})
        val posted = CountDownLatch(1); val exit = CountDownLatch(1)
        val worker = Thread {
            session.markWorkerRetired()
            session.main.post { session.workerFinished(false) }
            posted.countDown()
            while (exit.count > 0) try { exit.await() } catch (_: InterruptedException) { }
        }
        try {
            session.recognized = arrayListOf(ScreenTranslator.Region(Rect(1, 1, 20, 20), "original"))
            session.memo.rememberTranslation("tr", "en", "original", "accepted")
            session.busy = true; session.worker = worker; session.markWorkerStarted()
            worker.start(); assertTrue(posted.await(5, TimeUnit.SECONDS)); assertTrue(worker.isAlive)
            session.close() // Removes the already-posted UI callback while its thread is alive.
            assertNull(session.recognized); assertNull(session.memo.translation("tr", "en", "original"))
            assertFalse(image.isRecycled)
            shadowOf(Looper.getMainLooper()).idle()
        } finally { exit.countDown(); worker.join(5000); session.close(); image.recycle() }
    }
}
