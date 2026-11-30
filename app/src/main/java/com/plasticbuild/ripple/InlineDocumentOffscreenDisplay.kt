package com.plasticbuild.ripple

import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoDisplay
import org.mozilla.geckoview.GeckoSession
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A frame callback queues once; only Main resolves the current owner callback. */
internal class InlineDocumentFailureRelay(
    private val post: (() -> Unit) -> Unit,
    callback: () -> Unit,
) {
    private val callback = AtomicReference<(() -> Unit)?>(callback)
    private val queued = AtomicBoolean()

    fun signal() {
        if (callback.get() != null && queued.compareAndSet(false, true)) {
            val holder = callback
            post { holder.get()?.invoke() }
        }
    }

    /** Retirement stops owner notifications, never the producer's frame drain. */
    fun drain(consumeAndClose: () -> Unit) {
        try { consumeAndClose() } catch (_: Exception) { signal() }
    }

    fun close() { callback.set(null) }
}

/** One automatic job's drawing target. It never reads, copies or persists rendered pixels. */
internal class InlineDocumentOffscreenDisplay(
    private val backend: Backend,
    private val ownerAvailable: () -> Boolean,
    private val failed: () -> Unit,
) {
    internal interface Backend {
        /** Called on Main. Register resources before any callback can fail. */
        fun attach(onFailure: () -> Unit)
        /** Called on Main; stop Gecko using the surface before consumer disposal. */
        fun detach()
        /** Independent completion only after consumer close and actual off-Main thread termination. */
        fun closeConsumer(): Deferred<Unit>
    }

    private val closed = AtomicBoolean()
    private val failureReported = AtomicBoolean()
    private val cleanup = CompletableDeferred<Unit>()
    private var attached = false // Main only.

    fun attach(): Boolean {
        check(!attached && !closed.get())
        if (!ownerAvailable()) return false
        attached = true
        try { backend.attach(::backendFailed) }
        catch (_: Exception) {
            backendFailed()
            close()
            throw IOException("Document drawing target could not start")
        }
        if (closed.get() || !ownerAvailable() || failureReported.get()) {
            close()
            return false
        }
        return true
    }

    private fun backendFailed() {
        if (!closed.get() && ownerAvailable() && failureReported.compareAndSet(false, true)) failed()
    }

    fun close(afterDetach: () -> Unit = {}): Deferred<Unit> {
        if (!closed.compareAndSet(false, true)) {
            afterDetach() // Host still closes a partially opened session after setup failure.
            return cleanup
        }
        var detached = true
        try { backend.detach() } catch (_: Exception) { detached = false }
        try { afterDetach() } catch (_: Exception) { detached = false }
        val finished = try { backend.closeConsumer() } catch (_: Exception) { null }
        if (finished == null) cleanup.completeExceptionally(cleanupFailure())
        else finished.invokeOnCompletion { failure ->
            if (!detached || failure != null) cleanup.completeExceptionally(cleanupFailure())
            else cleanup.complete(Unit)
        }
        return cleanup
    }

    companion object {
        fun forSession(session: GeckoSession, ownerAvailable: () -> Boolean, failed: () -> Unit) =
            InlineDocumentOffscreenDisplay(AndroidBackend(session), ownerAvailable, failed)

        /** Wait for BOTH real callbacks, including on failure; no canceled caller Job owns this. */
        fun awaitCleanup(first: Deferred<Unit>, second: Deferred<Unit>): Deferred<Unit> {
            val result = CompletableDeferred<Unit>()
            val remaining = AtomicInteger(2)
            val failureSeen = AtomicBoolean()
            for (completion in listOf(first, second)) completion.invokeOnCompletion { failure ->
                if (failure != null) failureSeen.set(true)
                if (remaining.decrementAndGet() == 0) {
                    if (failureSeen.get()) result.completeExceptionally(cleanupFailure())
                    else result.complete(Unit)
                }
            }
            return result
        }

        private fun cleanupFailure() = IOException("Document drawing target did not finish closing")
    }

    private class AndroidBackend(private val session: GeckoSession) : Backend {
        private var display: GeckoDisplay? = null
        private var reader: ImageReader? = null
        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private var surfaceMayBeInUse = false // Main only; false only after detach acknowledgment.
        private val closing = AtomicBoolean()
        private var failureRelay: InlineDocumentFailureRelay? = null // Main only.
        private val consumerCompletion = CompletableDeferred<Unit>()
        private var consumerCloseStarted = false // Main only.

        private fun mainThread() { check(Looper.myLooper() === Looper.getMainLooper()) }

        override fun attach(onFailure: () -> Unit) {
            mainThread()
            check(display == null && reader == null && thread == null && !closing.get())
            val mainHandler = Handler(Looper.getMainLooper())
            val reportFailure = InlineDocumentFailureRelay({ work -> mainHandler.post { work() }; Unit }, onFailure)
                .also { failureRelay = it }
            val frames = HandlerThread("RippleDocumentFrames").also { thread = it; it.start() }
            val frameHandler = Handler(frames.looper).also { handler = it }
            // These are consumer flags. The EGL producer supplies its own GPU render usage.
            val images = ImageReader.newInstance(8, 8, PixelFormat.RGBA_8888, 2,
                HardwareBuffer.USAGE_CPU_READ_RARELY).also { reader = it }
            images.setOnImageAvailableListener({ available ->
                reportFailure.drain {
                    val image = available.acquireLatestImage()
                    try { /* Deliberately discard without reading planes or buffers. */ }
                    finally { image?.close() }
                }
            }, frameHandler)
            val owned = session.acquireDisplay().also { display = it }
            surfaceMayBeInUse = true
            owned.surfaceChanged(GeckoDisplay.SurfaceInfo.Builder(images.surface).size(8, 8)
                .newSurfaceProvider { reportFailure.signal() }.build())
        }

        override fun detach() {
            mainThread()
            closing.set(true)
            failureRelay?.close() // A queued Main callback never retains a retired owner.
            failureRelay = null
            val owned = display
            display = null
            if (owned != null) {
                try { owned.surfaceDestroyed(); surfaceMayBeInUse = false }
                finally { session.releaseDisplay(owned) }
            }
        }

        override fun closeConsumer(): Deferred<Unit> {
            mainThread()
            if (consumerCloseStarted) return consumerCompletion
            consumerCloseStarted = true
            closing.set(true)
            val frames = thread
            val frameHandler = handler
            val images = reader
            val unsafeSurface = surfaceMayBeInUse
            thread = null; handler = null; reader = null
            if (frames == null) {
                consumerCompletion.complete(Unit)
                return consumerCompletion
            }
            if (unsafeSurface) {
                // Do not finalize/recycle a consumer while Gecko's detach is unacknowledged.
                // Keep draining while its producer might still be waiting for queue space.
                // Only the tiny reader/thread and relay with its owner callback cleared survive.
                // The single dedicated runtime remains occupied until process restart.
                check(blockedConsumer.compareAndSet(null, BlockedConsumer(requireNotNull(images), frames)))
                return consumerCompletion // No unsafe recycle, thread stop, or false completion.
            }
            val failure = AtomicReference<Exception?>()
            val posted = try { frameHandler?.post {
                try {
                    images?.setOnImageAvailableListener(null, null)
                    images?.close()
                }
                catch (_: Exception) { failure.set(cleanupFailure()) }
                finally {
                    try { frames.quitSafely() } catch (_: Exception) { failure.set(cleanupFailure()) }
                }
            } == true } catch (_: Exception) { failure.set(cleanupFailure()); false }
            if (!posted) try { frames.quitSafely() } catch (_: Exception) { failure.set(cleanupFailure()) }
            // Independent from the canceled document coroutine. Never join on Main.
            val closer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            closer.launch {
                try {
                    frames.join(2_000)
                    if (frames.isAlive) {
                        failure.set(cleanupFailure())
                        // Keep the actual Deferred pending and the runtime lease occupied.
                        // Only this independent IO waiter is blocked; coordinator cleanup is
                        // separately bounded and reports CleanupBlocked without releasing it.
                        frames.join()
                    }
                    if (!posted) {
                        // No reader callback can still run after the thread has terminated.
                        images?.setOnImageAvailableListener(null, null)
                        images?.close()
                        throw cleanupFailure() // Rejected close queue fails cleanup.
                    }
                    if (failure.get() != null) throw cleanupFailure()
                    consumerCompletion.complete(Unit)
                } catch (_: Exception) {
                    // No timer/interruption may report actual termination while still live.
                    if (!frames.isAlive)
                        consumerCompletion.completeExceptionally(cleanupFailure())
                }
                finally { closer.cancel() }
            }
            return consumerCompletion
        }

        companion object {
            private data class BlockedConsumer(val reader: ImageReader, val thread: HandlerThread)
            private val blockedConsumer = AtomicReference<BlockedConsumer?>()
        }
    }
}
