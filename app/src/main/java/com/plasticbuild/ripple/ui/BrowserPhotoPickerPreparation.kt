package com.plasticbuild.ripple.ui

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.IdentityHashMap

/** Main-thread request ownership around the suspending photo privacy boundary. */
internal class BrowserPhotoPickerPreparation<T>(
    private val scope: CoroutineScope,
    private val prepare: suspend (Array<Uri>?) -> T?,
    private val discard: (T) -> Unit,
) {
    private class Work { lateinit var job: Job }
    private var pending: Work? = null
    private val retained = IdentityHashMap<Any, MutableList<T>>()

    fun start(owner: Any, candidates: Array<Uri>?, owns: () -> Boolean, deliver: (T?) -> Unit) {
        cancelPending()
        val work = Work()
        work.job = scope.launch(start = CoroutineStart.LAZY) {
            var prepared: T? = null
            try {
                if (!owns()) return@launch
                prepared = prepare(candidates)
                ensureActive()
                if (pending !== work || !owns()) return@launch
                val ready = prepared
                pending = null
                // Chromium reads asynchronously after ValueCallback returns. Keep only
                // these private copies until the owning WebView is actually released.
                if (ready != null) retained.getOrPut(owner) { mutableListOf() }.add(ready)
                prepared = null
                deliver(ready)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (pending === work && owns()) { pending = null; deliver(null) }
            } catch (_: OutOfMemoryError) {
                if (pending === work && owns()) { pending = null; deliver(null) }
            } finally {
                prepared?.let(discard)
                if (pending === work) pending = null
            }
        }
        pending = work
        work.job.start()
    }

    fun cancelPending() {
        val work = pending
        pending = null
        work?.job?.cancel()
    }

    fun release(owner: Any) { retained.remove(owner)?.forEach(discard) }

    fun close() {
        cancelPending()
        retained.values.forEach { copies -> copies.forEach(discard) }
        retained.clear()
    }
}
