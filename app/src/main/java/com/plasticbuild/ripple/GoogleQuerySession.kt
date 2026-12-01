package com.plasticbuild.ripple

/** A lazy temporary browser owner for one explicit search, not a Ghost chat. */
internal class GoogleQuerySession(
    private val open: () -> String = BrowserPrivacy::openGoogleQuerySession,
    private val retire: (String) -> Unit = { BrowserPrivacy.closeGoogleQuerySession(it) },
) : java.io.Closeable {
    private var token: String? = null
    private var closed = false
    @Synchronized fun browserToken(): String {
        check(!closed) { "This Google query owner was retired" }
        return token ?: open().also { token = it }
    }
    override fun close() {
        val old = synchronized(this) {
            if (closed) return
            closed = true
            token.also { token = null }
        }
        old?.let(retire)
    }
}
