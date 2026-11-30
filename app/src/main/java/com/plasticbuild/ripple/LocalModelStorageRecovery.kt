package com.plasticbuild.ripple

import java.io.IOException

/** Presentation/recovery only. Never changes integrity checks, retries, or installation state. */
internal object LocalModelStorageRecovery {
    private val noSpace = Regex("(?i)(?:\\bENOSPC\\b|\\bNo space left on device\\b)")

    fun canDiscardPartial(installed: Boolean, working: Boolean, bytes: Long): Boolean =
        !installed && !working && bytes > 0

    /** Rechecked under the model storage mutex, rather than trusting a prior UI snapshot. */
    fun requirePartialDiscard(installed: Boolean, working: Boolean) {
        if (working) throw IOException("Model files are busy. Pause downloads and try again.")
        if (installed) throw IOException(
            "This model has finished installing. Use Remove model if you want to delete the installed pack.")
    }

    fun failureMessage(failure: Exception, fallback: String, importing: Boolean = false): String {
        // FileOutputStream/fsync on Android reports ENOSPC in IOException or its
        // ErrnoException cause. Walk only a bounded cause chain; no stack traces or paths.
        var cause: Throwable? = failure
        repeat(8) {
            val current = cause ?: return failure.message ?: fallback
            if (noSpace.containsMatchIn(current.message.orEmpty())) return if (importing)
                "Storage filled up while importing the model. Free some space and retry. Existing models are unchanged."
            else "Storage filled up while downloading the model. Free some space, or discard an incomplete download in Local AI settings, then retry."
            cause = current.cause
        }
        return failure.message ?: fallback
    }
}
