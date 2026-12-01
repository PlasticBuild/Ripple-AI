package com.plasticbuild.ripple

import java.util.concurrent.atomic.AtomicLong

/** A selected result may reach the clipboard once, while the same selection still owns it. */
internal class CaptureCopyDelivery {
    private val revision = AtomicLong()
    fun begin(): Long = revision.incrementAndGet()
    fun current(request: Long): Boolean = revision.get() == request
    fun invalidate() { revision.incrementAndGet() }
    fun take(request: Long): Boolean = revision.compareAndSet(request, request + 1)
}
