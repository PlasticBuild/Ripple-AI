package com.plasticbuild.ripple

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CaptureTextScanTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes.add(it) }
    @After fun releaseScopes() { scopes.forEach { it.cancel() } }

    @Test fun openingCopyTextJoinsTheSilentScan() = runBlocking {
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<List<String>>()
        val scan = CaptureTextScan(scope()) { calls.incrementAndGet(); entered.complete(Unit); gate.await() }
        val warmed = scan.start()
        withTimeout(5000) { entered.await() }
        val selected = async { scan.await() }
        val words = listOf("sakalı", "test", "etmek")
        gate.complete(words)
        assertSame(words, withTimeout(5000) { selected.await() })
        assertSame(warmed, scan.start())
        assertEquals(1, calls.get())
    }

    @Test fun smartScanCopyTextAndBackgroundAnalysisShareOneResult() = runBlocking {
        val calls = AtomicInteger()
        val gate = CompletableDeferred<List<String>>()
        val words = listOf("https://example.com", "sakalı", "test", "etmek")
        val scan = CaptureTextScan(scope()) { calls.incrementAndGet(); gate.await() }
        scan.start()
        val consumers = List(3) { async { scan.await() } }
        gate.complete(words)
        consumers.forEach { assertSame(words, withTimeout(5000) { it.await() }) }
        assertEquals(1, calls.get())
    }

    @Test fun reopeningCopyTextReusesCompletedWords() = runBlocking {
        val calls = AtomicInteger()
        val words = listOf("English", "Türkçe", "中文")
        val scan = CaptureTextScan(scope()) { calls.incrementAndGet(); words }
        assertSame(words, withTimeout(5000) { scan.start().await() })
        repeat(3) { assertSame(words, scan.await()) }
        assertEquals(1, calls.get())
    }

    @Test fun closingCopyTextDoesNotCancelTheSharedScan() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<String>()
        val scan = CaptureTextScan(scope()) { entered.complete(Unit); gate.await() }
        val producer = scan.start()
        withTimeout(5000) { entered.await() }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { scan.await() }
        waiter.cancelAndJoin()
        assertFalse(producer.isCancelled)
        gate.complete("same capture")
        assertEquals("same capture", withTimeout(5000) { scan.await() })
    }

    @Test fun closingTheOverlayInterruptsRecognitionAndRejectsRestart() = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val scan = CaptureTextScan(scope()) {
            runInterruptible {
                entered.countDown()
                try { CountDownLatch(1).await(); "unexpected" }
                catch (error: InterruptedException) { interrupted.set(true); throw error }
            }
        }
        val producer = scan.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        scan.close()
        withTimeout(5000) { producer.join() }
        assertTrue(producer.isCancelled)
        assertTrue(interrupted.get())
        try { scan.start(); fail("Closed capture restarted") } catch (_: IllegalStateException) { }
    }

    @Test fun failedSilentScanCanRetryWhenCopyTextOpens() = runBlocking {
        val calls = AtomicInteger()
        val scan = CaptureTextScan(scope()) {
            if (calls.incrementAndGet() == 1) error("Reader unavailable")
            "retried"
        }
        val failed = scan.start()
        withTimeout(5000) { failed.join() }
        assertTrue(failed.isCancelled)
        assertEquals("retried", withTimeout(5000) { scan.await() })
        assertEquals(2, calls.get())
    }

    @Test fun capturesNeverShareTextOrGeometry() = runBlocking {
        val first = CaptureTextScan(scope()) { listOf("first capture") }
        val second = CaptureTextScan(scope()) { listOf("second capture") }
        assertEquals(listOf("first capture"), withTimeout(5000) { first.await() })
        first.close()
        assertEquals(listOf("second capture"), withTimeout(5000) { second.await() })
    }

    @Test fun emptySuccessfulScanIsCached() = runBlocking {
        val calls = AtomicInteger()
        val scan = CaptureTextScan(scope()) { calls.incrementAndGet(); emptyList<String>() }
        withTimeout(5000) { scan.await() }
        scan.await()
        assertEquals(1, calls.get())
    }

    @Test fun hidingCaptureInterruptsUnfinishedScanAndReturnCanRetry(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val calls = AtomicInteger()
        val scan = CaptureTextScan(scope()) {
            if (calls.incrementAndGet() == 1) runInterruptible {
                entered.countDown()
                try { CountDownLatch(1).await() }
                catch (error: InterruptedException) { interrupted.set(true); throw error }
            }
            "original capture"
        }
        val first = scan.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        scan.pause()
        withTimeout(5000) { first.join() }
        assertTrue(interrupted.get())
        try { scan.start(); fail("Hidden capture restarted OCR") } catch (_: CancellationException) { }
        scan.resume()
        assertEquals("original capture", withTimeout(5000) { scan.await() })
        assertEquals(2, calls.get())
    }

    @Test fun hidingAndReturningKeepsCompletedRecognitionIdentity(): Unit = runBlocking {
        val calls = AtomicInteger()
        val words = listOf("Türkçe", "original bounds")
        val scan = CaptureTextScan(scope()) { calls.incrementAndGet(); words }
        assertSame(words, scan.await())
        scan.pause()
        assertSame(words, scan.await())
        scan.resume()
        assertSame(words, scan.await())
        assertEquals(1, calls.get())
    }
}
