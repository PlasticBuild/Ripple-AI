package com.plasticbuild.ripple

/**
 * Main-thread ownership of one accepted native-message channel. The pinned Gecko157 Port may
 * still receive an already-queued disconnect callback after public disconnect(), and its native
 * dispatcher shutdown is not idempotent. Only never-accepted duplicates may be rejected here;
 * accepted channels retire solely through their exact extension-disconnect callback.
 */
internal class InlineDocumentGateChannel<P : Any>(private val rejectUnaccepted: (P) -> Unit) {
    var current: P? = null
        private set

    fun accept(candidate: P): Boolean {
        if (current === candidate) return true
        if (current != null) {
            rejectUnaccepted(candidate)
            return false
        }
        current = candidate
        return true
    }

    fun disconnected(candidate: P): Boolean {
        if (current !== candidate) return false
        current = null
        return true
    }
}
