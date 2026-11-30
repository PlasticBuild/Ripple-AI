package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A single optional preload yields to explicit work. This does not grant a runtime ticket. */
internal class LocalAiPreloadPriority {
    private class Owner(val passiveKey: String? = null) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Owner>
    }
    private data class Passive(val key: String, val job: Job)
    private val lock = Any()
    private val foreground = mutableSetOf<Job>()
    private var passive: Passive? = null

    suspend fun <T> foreground(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        if (currentCoroutineContext()[Owner] != null) return block()
        return coroutineScope {
            val job = currentCoroutineContext()[Job]!!
            val cancelled = synchronized(lock) { foreground += job; passive.also { passive = null } }
            cancelled?.job?.cancel(CancellationException("Local AI preparation yielded to your request"))
            try { withContext(Owner()) { block() } }
            finally { synchronized(lock) { foreground -= job } }
        }
    }

    suspend fun <T> preload(key: String, block: suspend () -> T): T = coroutineScope {
        currentCoroutineContext().ensureActive()
        val job = currentCoroutineContext()[Job]!!
        synchronized(lock) {
            if (foreground.isNotEmpty() || passive != null)
                throw CancellationException("Local AI is already in use")
            passive = Passive(key, job)
        }
        try { withContext(Owner(key)) { block() } }
        finally { synchronized(lock) { if (passive?.job === job) passive = null; foreground -= job } }
    }

    /** Opening the prepared tab keeps its exact in-flight request, never starts another. */
    fun promote(key: String) = synchronized(lock) {
        passive?.takeIf { it.key == key }?.let { foreground += it.job; passive = null }
        Unit
    }
}
