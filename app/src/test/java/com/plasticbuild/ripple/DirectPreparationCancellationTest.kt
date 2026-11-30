package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real prepare/cleanup with generated pixels. Cancellation happens before FileProvider or any network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DirectPreparationCancellationTest {
    @Test fun canceledPreparationDiscardsItsFileAndAFreshExplicitJobCanStart() = runBlocking<Unit> {
        val app: android.app.Application = RuntimeEnvironment.getApplication()
        val root = File(app.cacheDir, "direct-cancel-${UUID.randomUUID()}")
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        val calls = AtomicInteger()
        var entered = CountDownLatch(1)
        var release = CountDownLatch(1)
        val context = object : ContextWrapper(app) {
            override fun getCacheDir(): File {
                calls.incrementAndGet()
                entered.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (release.count > 0 && System.nanoTime() < deadline) {
                    try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
                }
                check(release.count == 0L) { "Synthetic preparation gate timed out" }
                return root
            }
        }
        try {
            // Each attempt has its own Job; a canceled request cannot poison an explicit later one.
            repeat(2) { index ->
                entered = CountDownLatch(1); release = CountDownLatch(1)
                val pending = async(Dispatchers.Default) { DirectImageUpload.prepare(context, image, "Google", index + 1) }
                try {
                    withContext(Dispatchers.IO) { assertTrue(entered.await(2, TimeUnit.SECONDS)) }
                    pending.cancel()
                    release.countDown()
                    withTimeout(2_000) { pending.join() }
                    assertTrue(pending.isCancelled)
                    assertEquals(index + 1, calls.get())
                    assertTrue("Canceled JPEG must be removed after the worker unwinds",
                        File(root, "search-upload").listFiles().orEmpty().isEmpty())
                    assertFalse("Preparation never owns the original bitmap", image.isRecycled)
                } finally { release.countDown(); pending.cancelAndJoin() }
            }
        } finally { release.countDown(); image.recycle(); root.deleteRecursively() }
    }
}
