package com.plasticbuild.ripple

import java.util.concurrent.atomic.AtomicLong

/** A mounted pane owns a distinct epoch. Returning to it never revives an old turn. */
internal class AutomaticVulkanUiRegistration : AutoCloseable {
    private val lock = Any()
    private var mounted: Mount? = null

    fun mount(visibleNow: () -> Boolean): Mount {
        val next = Mount(epochs.incrementAndGet(), visibleNow)
        val previous = synchronized(lock) { mounted.also { mounted = next } }
        previous?.close()
        return next
    }

    fun accept(stillAccepted: () -> Boolean): AutomaticVulkanUiLease? =
        synchronized(lock) { mounted }?.accept(stillAccepted)

    /** Stop/supersession retires accepted turns but permits a later explicit Send. */
    fun cancelAccepted() { synchronized(lock) { mounted }?.cancelAccepted() }

    override fun close() {
        val previous = synchronized(lock) { mounted.also { mounted = null } }
        previous?.close()
    }

    inner class Mount internal constructor(val epoch: Long, private val visibleNow: () -> Boolean) : AutoCloseable {
        private var closed = false
        private val leases = linkedSetOf<AutomaticVulkanUiLease>()

        private fun current(): Boolean {
            val owns = synchronized(lock) { !closed && mounted === this }
            if (!owns || !runCatching(visibleNow).getOrDefault(false)) { close(); return false }
            return true
        }

        internal fun accept(stillAccepted: () -> Boolean): AutomaticVulkanUiLease? {
            if (!current()) return null
            val lease = AutomaticVulkanUiLease(epoch, { current() && stillAccepted() }) { released ->
                synchronized(lock) { leases.remove(released) }
            }
            val admitted = synchronized(lock) {
                if (closed || mounted !== this) false else { leases.add(lease); true }
            }
            if (!admitted || !lease.current()) { lease.close(); return null }
            return lease
        }

        internal fun cancelAccepted() {
            val previous = synchronized(lock) { leases.toList().also { leases.clear() } }
            previous.forEach(AutomaticVulkanUiLease::close)
        }

        override fun close() {
            val previous = synchronized(lock) {
                if (closed) return
                closed = true
                if (mounted === this) mounted = null
                leases.toList().also { leases.clear() }
            }
            previous.forEach(AutomaticVulkanUiLease::close)
        }
    }

    private companion object { val epochs = AtomicLong() }
}

/** Cancellation listeners run outside the lock, including registration after revocation. */
internal class AutomaticVulkanUiLease internal constructor(val epoch: Long,
    private val visibleNow: () -> Boolean, private val released: (AutomaticVulkanUiLease) -> Unit) : AutoCloseable {
    private val lock = Any()
    private var revoked = false
    private val listeners = linkedMapOf<Any, () -> Unit>()

    fun current(): Boolean {
        if (synchronized(lock) { revoked }) return false
        if (!runCatching(visibleNow).getOrDefault(false)) { close(); return false }
        return !synchronized(lock) { revoked }
    }

    fun onRevoked(cancel: () -> Unit): AutoCloseable {
        val key = Any()
        val immediate = synchronized(lock) {
            if (revoked) true else { listeners[key] = cancel; false }
        }
        if (immediate) cancel()
        return AutoCloseable { synchronized(lock) { listeners.remove(key) }; Unit }
    }

    override fun close() {
        val callbacks = synchronized(lock) {
            if (revoked) return
            revoked = true
            listeners.values.toList().also { listeners.clear() }
        }
        released(this)
        // One failed cancellation callback must not prevent other owned trial cleanup.
        callbacks.forEach { runCatching(it) }
    }
}
