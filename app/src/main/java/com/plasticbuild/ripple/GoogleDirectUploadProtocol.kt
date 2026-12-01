package com.plasticbuild.ripple

/** Local upload receipts only. A supplied file is not proof of a Google response. */
internal class GoogleDirectUploadProtocol(
    private val clock: () -> Long,
    private val changed: (Snapshot) -> Unit = {},
) {
    enum class Phase { PREPARING, WAITING_FOR_CHOOSER, UPLOADING, RESULT_READY, ATTENTION, STOPPED }
    enum class Reason { TOUCH_REFUSED, CHOOSER_REFUSED, PAGE_UNAVAILABLE, NETWORK_ERROR, HTTP_ERROR, VERIFICATION, PREPARATION_TIMEOUT, UPLOAD_TIMEOUT }
    data class Snapshot(val phase: Phase, val fileSupplied: Boolean, val reason: Reason? = null) {
        val terminal get() = phase in setOf(Phase.RESULT_READY, Phase.ATTENTION, Phase.STOPPED)
        val canStop get() = !terminal && !fileSupplied
        val canRetry get() = !fileSupplied && phase in setOf(Phase.ATTENTION, Phase.STOPPED)
        val detail: String get() = when (phase) {
            Phase.PREPARING -> "Preparing the selected image for Google…"
            Phase.WAITING_FOR_CHOOSER -> "Waiting for Google's image upload control…"
            Phase.UPLOADING -> "Image handed to Google's upload control. Waiting for a result…"
            Phase.RESULT_READY -> "Google's image result is ready."
            Phase.STOPPED -> if (fileSupplied) "Stopped waiting. Google may already have received the image." else "Image preparation stopped."
            Phase.ATTENTION -> when (reason) {
                Reason.TOUCH_REFUSED -> "Google's image upload control did not accept the touch."
                Reason.CHOOSER_REFUSED -> "Google's file request could not accept this selection."
                Reason.NETWORK_ERROR -> "Google's image page could not load. The selection was not retried."
                Reason.HTTP_ERROR -> "Google's image page returned an error. The selection was not retried."
                Reason.VERIFICATION -> "Google requires verification or consent. Complete it yourself; the selection was not retried."
                Reason.PREPARATION_TIMEOUT -> "Google's image upload control did not become ready."
                Reason.UPLOAD_TIMEOUT -> "Google has not confirmed an image result. The image may already have been received."
                else -> "Google's image handoff needs attention."
            }
        }
    }

    var snapshot = Snapshot(Phase.PREPARING, false); private set
    var deadline = clock() + 20_000L; private set
    private val attempted = mutableSetOf<String>()
    fun start() { changed(snapshot) }
    fun touched(target: String) = target in attempted
    private fun publish(next: Snapshot) { snapshot = next; changed(next) }
    fun poll(): Boolean {
        if (snapshot.terminal) return false
        if (clock() >= deadline) attention(if (snapshot.fileSupplied) Reason.UPLOAD_TIMEOUT else Reason.PREPARATION_TIMEOUT)
        return !snapshot.terminal
    }
    /** Arm before dispatch: Chromium can synchronously deliver the chooser during touch(). */
    fun touch(target: String, arm: () -> Unit, dispatch: () -> Boolean, clear: () -> Unit): Boolean {
        if (!poll() || snapshot.fileSupplied || !attempted.add(target)) return false
        arm()
        publish(Snapshot(Phase.WAITING_FOR_CHOOSER, false))
        val accepted = try { dispatch() } catch (_: Exception) { false }
        // A synchronous file callback is stronger evidence than dispatchTouchEvent's return value.
        if (!accepted && !snapshot.fileSupplied) {
            clear()
            attention(Reason.TOUCH_REFUSED)
        }
        return accepted || snapshot.fileSupplied
    }
    /** Called for an already claimed/supplied file, not a fresh permission check. */
    fun supplied(): Boolean {
        // A deadline can cross between the guarded chooser claim and this actual receipt.
        // Do not erase evidence of bytes supplied or incorrectly make them retryable.
        if (snapshot.terminal || snapshot.fileSupplied) return false
        deadline = clock() + 60_000L
        publish(Snapshot(Phase.UPLOADING, true))
        return true
    }
    fun result() { if (poll() && snapshot.fileSupplied) publish(Snapshot(Phase.RESULT_READY, true)) }
    fun attention(reason: Reason = Reason.PAGE_UNAVAILABLE) {
        if (!snapshot.terminal) publish(Snapshot(Phase.ATTENTION, snapshot.fileSupplied, reason))
    }
    fun stop() { if (!snapshot.terminal) publish(Snapshot(Phase.STOPPED, snapshot.fileSupplied)) }
}

/** Same admission for button/IME; this projects existing readiness, not a new send permission. */
internal object GoogleSendAdmission {
    data class Result(val enabled: Boolean, val detail: String?)
    fun project(submissionEnabled: Boolean, active: Boolean, composerEnabled: Boolean,
        hasDraft: Boolean, deliveryReady: Boolean, upload: GoogleDirectUploadProtocol.Snapshot?, imageStopped: Boolean = false): Result = when {
        !hasDraft -> Result(false, null)
        !submissionEnabled || !active -> Result(false, "Google is not active. Your draft is kept.")
        imageStopped -> Result(false, upload?.detail ?: "Image preparation stopped. Your draft is kept.")
        !composerEnabled -> Result(false, "A previous message is held for review. Your draft is kept.")
        !deliveryReady -> Result(false, upload?.detail ?: "Waiting for Google's page to become ready. Your draft is kept.")
        else -> Result(true, null)
    }
}
