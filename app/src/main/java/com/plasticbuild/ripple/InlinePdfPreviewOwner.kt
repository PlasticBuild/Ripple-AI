package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

internal data class InlinePdfPreviewPage<T : Any>(val index: Int, val count: Int, val frame: T)

/** Native render/close may not respond to interruption. Keep its lease until actual completion. */
internal class InlinePdfPreviewOwner<T : Any>(
    private val ownerAvailable: () -> Boolean,
    private val renderPage: suspend (Int, Int) -> InlinePdfPreviewPage<T>,
    private val discardUnpublished: (T) -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val lane: Mutex = renderLane,
) {
    private val retired = AtomicBoolean(false)

    fun retire() { retired.set(true) }
    fun mayPublish(): Boolean = !retired.get() && ownerAvailable()

    suspend fun render(index: Int, width: Int): InlinePdfPreviewPage<T> = lane.withLock {
        require(index >= 0 && width in 1..InlinePdfPreviewSize.MAX_WIDTH)
        currentCoroutineContext().ensureActive()
        if (!mayPublish()) throw CancellationException("PDF preview closed.")
        var rendered: InlinePdfPreviewPage<T>? = null
        try {
            withContext(worker + NonCancellable) {
                if (retired.get()) throw CancellationException("PDF preview closed.")
                // Retain the result here: dispatching back to a cancelled caller can throw
                // before withContext returns its value, but the unpublished frame still needs release.
                rendered = renderPage(index, width)
            }
            currentCoroutineContext().ensureActive()
            if (!mayPublish()) throw CancellationException("PDF preview closed.")
            val candidate = checkNotNull(rendered)
            check(candidate.index == index && candidate.count > index) { "PDF preview page changed." }
            candidate
        } catch (failure: Throwable) {
            rendered?.let { discardUnpublished(it.frame) }
            throw failure
        }
    }

    companion object { private val renderLane = Mutex() }
}

/** Bound both axes and allocation even for unusually large or narrow PDF page boxes. */
internal object InlinePdfPreviewSize {
    const val MAX_WIDTH = 1200
    const val MAX_HEIGHT = 1600
    const val MAX_PIXELS = 1_600_000
    fun fit(width: Int, height: Int, targetWidth: Int): Pair<Int, Int> {
        require(width > 0 && height > 0 && targetWidth in 1..MAX_WIDTH)
        val w = width.toDouble(); val h = height.toDouble()
        val scale = min(targetWidth / w, min(MAX_HEIGHT / h, sqrt(MAX_PIXELS / (w * h))))
        return floor(w * scale).toInt().coerceIn(1, targetWidth) to
            floor(h * scale).toInt().coerceIn(1, MAX_HEIGHT)
    }
}
