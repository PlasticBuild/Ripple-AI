package com.plasticbuild.ripple

import kotlinx.coroutines.Job

/** Main-thread owner for the capture's preparation, never a visible chat or completed page.
 * Lifecycle cancellation is immediate; returning to RESUMED is not a new request/consent.
 */
internal class CapturePreparationOwner(private var resumed: Boolean) {
    internal data class UploadKey(val revision: Int, val engine: String, val attempt: Int)
    private var closed = false
    var epoch: Long = 0; private set
    private var backgroundAttempted = false
    private var backgroundOwned = false
    private var backgroundCancel: (() -> Unit)? = null
    private var uploadRevision: Int? = null
    private val interruptedAttempts = mutableSetOf<UploadKey>()
    private var uploadKey: UploadKey? = null
    private var uploadJob: Job? = null
    private var uploadInterrupted: (() -> Unit)? = null

    fun resume() { if (!closed) resumed = true }
    fun pause() {
        resumed = false
        epoch++
        cancelBackground()
        cancelUpload()
    }
    fun close() { closed = true; pause() }

    fun claimBackground(preparation: Job): Boolean {
        if (closed || !resumed || backgroundAttempted) return false
        backgroundAttempted = true
        backgroundOwned = true
        backgroundCancel = { preparation.cancel() }
        return true
    }
    fun ownBackground(cancel: () -> Unit) {
        if (backgroundOwned && resumed && !closed) backgroundCancel = cancel else cancel()
    }
    fun promoteBackground() { backgroundOwned = false; backgroundCancel = null }
    fun cancelBackground() {
        backgroundOwned = false
        val cancel = backgroundCancel
        backgroundCancel = null
        cancel?.invoke()
    }

    fun claimUpload(key: UploadKey, job: Job, startedInEpoch: Long, onInterrupted: () -> Unit): Boolean {
        if (closed) return false
        // A stale effect cannot cancel or change the current revision's owner.
        if (!resumed || startedInEpoch != epoch) {
            interruptedAttempts.add(key)
            onInterrupted()
            return false
        }
        if (key in interruptedAttempts) { onInterrupted(); return false }
        if (uploadJob !== job && uploadKey == key) return false
        // Replacing the capture/attempt must not discard its only cancellation handle.
        if (uploadJob !== job && uploadJob != null) cancelUpload()
        if (closed || !resumed || startedInEpoch != epoch) { onInterrupted(); return false }
        if (uploadRevision != key.revision) {
            uploadRevision = key.revision
            interruptedAttempts.removeAll { it.revision != key.revision }
        }
        uploadKey = key
        uploadJob = job
        uploadInterrupted = onInterrupted
        return true
    }
    fun finishUpload(job: Job) {
        // A canceled old effect may unwind after a newer crop/retry took ownership.
        if (uploadJob === job) { uploadKey = null; uploadJob = null; uploadInterrupted = null }
    }
    private fun cancelUpload() {
        val job = uploadJob ?: return
        val interrupted = uploadInterrupted
        uploadKey?.let { interruptedAttempts.add(it) }
        uploadKey = null; uploadJob = null; uploadInterrupted = null
        if (job.isActive) { job.cancel(); interrupted?.invoke() }
    }
}
