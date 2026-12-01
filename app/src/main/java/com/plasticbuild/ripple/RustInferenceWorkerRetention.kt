package com.plasticbuild.ripple

/** Reconstructed Build61 worker lifecycle witness; it never substitutes for native join. */
internal class RustInferenceWorkerRetention(private val requireProcessDeath: Boolean) {
    @Volatile private var nativeIdle = false
    @Volatile private var invalidStream = false
    @Volatile private var retained = false

    fun beginNative() { nativeIdle = false; retained = false }
    fun acknowledgeIdle() { nativeIdle = !invalidStream; retained = nativeIdle && !requireProcessDeath }
    fun invalidate() { invalidStream = true; nativeIdle = false; retained = false }
    fun released() { nativeIdle = false; retained = false }
    fun canRetain(): Boolean = retained && !invalidStream && !requireProcessDeath

    fun cleanCancellation(code: Int, cancelled: Boolean): Boolean {
        retained = !requireProcessDeath && !invalidStream && nativeIdle && cancelled &&
            code in setOf(RustInferenceWorkerProtocol.CANCELLED, RustInferenceWorkerProtocol.TIMEOUT)
        return retained
    }

    fun cleanFailure(code: Int, cancelled: Boolean): Boolean {
        retained = !requireProcessDeath && !invalidStream && if (cancelled)
            code in setOf(RustInferenceWorkerProtocol.CANCELLED, RustInferenceWorkerProtocol.TIMEOUT)
        else code == RustInferenceWorkerProtocol.OK
        return retained
    }

    fun validatePiece(channel: Int, bytes: ByteArray): Boolean {
        val valid = channel in 0..1 && bytes.size in 1..RustInferenceWorkerProtocol.MAX_PIECE_BYTES &&
            runCatching { RustInferenceWorkerProtocol.text(bytes) }.isSuccess
        if (!valid) invalidate()
        return valid
    }
}

internal class RustInferenceRetainedNativeFailure : Exception()
