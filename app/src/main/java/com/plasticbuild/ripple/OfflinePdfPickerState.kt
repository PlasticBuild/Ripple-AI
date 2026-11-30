package com.plasticbuild.ripple

/** A picker result belongs to one workspace operation, even if another operation replaces it. */
internal class OfflinePdfPickerState(private val owner: String) : java.io.Closeable {
    enum class Kind { INPUT, OUTPUT }
    data class Request internal constructor(val owner: String, val serial: Long, val kind: Kind,
                                            val output: OfflinePdfArtifact?)
    private var serial = 0L
    private var pending: Request? = null
    private var closed = false

    @Synchronized fun input(): Request = begin(Kind.INPUT, null)
    @Synchronized fun output(artifact: OfflinePdfArtifact): Request = begin(Kind.OUTPUT, artifact)

    /** Claim once when Android delivers a result; asynchronous IO still checks [isCurrent]. */
    @Synchronized fun claim(request: Request): Boolean {
        if (!isCurrent(request) || pending !== request) return false
        pending = null
        return true
    }

    @Synchronized fun isCurrent(request: Request): Boolean =
        !closed && request.owner == owner && request.serial == serial

    @Synchronized override fun close() { closed = true; pending = null; serial++ }

    private fun begin(kind: Kind, artifact: OfflinePdfArtifact?): Request {
        check(!closed) { "This PDF workspace has closed." }
        return Request(owner, ++serial, kind, artifact).also { pending = it }
    }
}
