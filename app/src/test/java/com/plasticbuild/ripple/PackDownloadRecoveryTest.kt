package com.plasticbuild.ripple

import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PackDownloadRecoveryTest {
    private fun awaitSuccess(task: com.google.android.gms.tasks.Task<Void>) { val done = java.util.concurrent.CountDownLatch(1); task.addOnCompleteListener(Runnable::run) { done.countDown() }; assertTrue(done.await(10, TimeUnit.SECONDS)); assertTrue(task.isSuccessful) }
    @Test fun retriesCompletedTransientFailureThenSucceeds() {
        val calls = AtomicInteger()
        val task = PackDownloadRecovery.start {
            if (calls.incrementAndGet() == 1) Tasks.forException<Void>(IOException("No existing model file"))
            else Tasks.forResult<Void>(null)
        }
        awaitSuccess(task)
        assertEquals(2, calls.get())
    }

    @Test fun doesNotRetryPermanentFailureOrCancellation() {
        assertFalse(PackDownloadRecovery.retryable(IllegalArgumentException("bad language")))
        assertFalse(PackDownloadRecovery.retryable(CancellationException("cancelled")))
        val calls = AtomicInteger()
        val task = PackDownloadRecovery.start {
            calls.incrementAndGet()
            Tasks.forException<Void>(IllegalArgumentException("bad language"))
        }
        assertTrue(task.isComplete)
        assertFalse(task.isSuccessful)
        assertEquals(1, calls.get())
    }

    @Test fun neverStartsASecondDownloadWhileTheFirstIsPending() {
        val first = TaskCompletionSource<Void>()
        val calls = AtomicInteger()
        val task = PackDownloadRecovery.start { calls.incrementAndGet(); first.task }
        assertFalse(task.isComplete)
        assertEquals(1, calls.get())
        first.setResult(null)
        awaitSuccess(task)
        assertEquals(1, calls.get())
    }

    @Test fun permanentInnerCauseOverridesNetworkWrapper() {
        assertFalse(PackDownloadRecovery.retryable(IOException("download failed", CancellationException())))
        assertFalse(PackDownloadRecovery.retryable(IOException("download failed", SecurityException())))
        assertTrue(PackDownloadRecovery.retryable(IllegalStateException("No existing model file")))
    }

    @Test fun stopDuringBackoffPreventsAnAdditionalDownload() {
        val checks = AtomicInteger()
        val calls = AtomicInteger()
        val task = PackDownloadRecovery.start({
            calls.incrementAndGet()
            Tasks.forException<Void>(IOException("network"))
        }, { checks.incrementAndGet() == 1 })
        val done = java.util.concurrent.CountDownLatch(1)
        task.addOnCompleteListener(Runnable::run) { done.countDown() }
        assertTrue(done.await(6, TimeUnit.SECONDS))
        assertFalse(task.isSuccessful)
        assertEquals(1, calls.get())
    }

    @Test fun failureWhileCheckingRetryNeverLeavesDownloadPending() {
        val task = PackDownloadRecovery.start({
            Tasks.forException<Void>(IOException("network"))
        }, { throw IllegalStateException("operation closed") })
        assertTrue(task.isComplete)
        assertEquals("operation closed", task.exception?.message)
    }

    @Test fun repeatedMissingModelStopsAfterTwoRetries() {
        val calls = AtomicInteger()
        val task = PackDownloadRecovery.start {
            calls.incrementAndGet()
            Tasks.forException<Void>(IllegalStateException("No existing model file"))
        }
        val done = java.util.concurrent.CountDownLatch(1)
        task.addOnCompleteListener(Runnable::run) { done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertFalse(task.isSuccessful)
        assertEquals(3, calls.get())
    }

    @Test fun stoppedBulkSetupDoesNotRetry() {
        val calls = AtomicInteger()
        val task = PackDownloadRecovery.start({
            calls.incrementAndGet()
            Tasks.forException<Void>(IOException("network"))
        }, { false })
        assertTrue(task.isComplete)
        assertFalse(task.isSuccessful)
        assertEquals(1, calls.get())
    }
}
