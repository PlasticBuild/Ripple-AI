package com.plasticbuild.ripple

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext

/** One silent scan per frozen capture, shared by Copy Text, Smart Scan and optional AI analysis. */
internal class CaptureTextScan<T>(private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default, read: suspend () -> T) {
    private var producer: (suspend () -> T)? = read
    private class PendingRead<T>(private var producer: (suspend () -> T)?) {
        @Synchronized fun clear() { producer = null }
        @Synchronized private fun take(): suspend () -> T {
            val value = producer ?: throw CancellationException("Capture scan retired before dispatch")
            producer = null
            return value
        }
        suspend fun run(): T = take().invoke()
    }
    private var pending: Deferred<T>? = null
    private var queued: PendingRead<T>? = null
    private val serial = Mutex()
    private var closed = false
    private var paused = false

    @Synchronized
    fun start(): Deferred<T> {
        check(!closed) { "Capture closed" }
        pending?.takeUnless { it.isCancelled }?.let { return it }
        if (paused) throw kotlinx.coroutines.CancellationException("Capture is hidden")
        val work = PendingRead(checkNotNull(producer))
        val gate = serial
        queued = work
        // A cancelled runInterruptible producer can still own native cleanup.
        // Queued work captures only this detachable holder, never the capture owner.
        return scope.async(dispatcher) {
            gate.withLock {
                coroutineContext.ensureActive()
                work.run()
            }
        }.also { pending = it }
    }

    suspend fun await(): T = start().await()

    /** Keep successful words/geometry; an interrupted scan can retry on return. */
    @Synchronized fun pause() {
        paused = true
        pending?.takeUnless { it.isCompleted }?.let { queued?.clear(); it.cancel() }
    }
    @Synchronized fun resume() { if (!closed) paused = false }

    @Synchronized
    fun close() {
        closed = true
        producer = null
        queued?.clear()
        queued = null
        pending?.cancel()
        pending = null
    }
}
