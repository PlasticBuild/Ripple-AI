package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A lifecycle pause, distinct from Stop, policy revocation and ordinary cancellation. */
internal class LocalAiForegroundExit(val revisions: StateFlow<Long>, private val stillCurrent: () -> Boolean) :
    CancellationException("Local AI paused while the app is not in use") {
    fun isCurrent(): Boolean = stillCurrent()
    companion object {
        fun currentReason(cancelled: CancellationException): LocalAiForegroundExit? {
            // Coroutine scopes may wrap the original cancellation; never classify by text.
            var cause: Throwable? = cancelled
            repeat(8) {
                val current = cause ?: return null
                if (current is LocalAiForegroundExit) return current.takeIf { it.isCurrent() }
                cause = current.cause?.takeUnless { it === current }
            }
            return null
        }
        fun canOfferRetry(cancelled: CancellationException) = currentReason(cancelled) != null
    }
}

/** One selection gesture reserves admission before asynchronous preparation starts. */
internal fun interface LocalAiPreparationAdmission {
    suspend fun run(block: suspend () -> Unit)
}

/** Only exact dual retirement releases this exclusive request capability. */
internal interface LocalAiExperimentAdmission {
    fun ensureCurrent()
    fun confirmRetired()
}

/** Owns whole local operations, including preparation and time spent waiting for JNI. */
internal class LocalAiRequestGate(private val pauseChanged: (Boolean) -> Unit = {}) {
    private class Ticket(val epoch: Long, val userEpoch: Long, val automatic: Boolean, val background: BackgroundResponsePermit?,
        val preparationRevision: Long? = null) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Ticket>
    }
    private val lock = Any()
    private var epoch = 0L
    private var userEpoch = 0L
    private var paused = false
    private var preparationRevision = 0L
    private val preparationIssuer = Any()
    internal class PreparationStamp internal constructor(internal val issuer: Any, internal val epoch: Long,
        internal val userEpoch: Long, internal val revision: Long) { internal var consumed = false }
    /** Metadata only: no reservation, Stop reset, owner, model load, or runtime mutex. */
    fun capturePreparationStamp(): PreparationStamp {
        val (stamp, stale) = synchronized(lock) {
            PreparationStamp(preparationIssuer, epoch, userEpoch, ++preparationRevision) to
                owners.filterValues { it.preparationRevision != null }.keys.toList()
        }
        stale.forEach { it.cancel(CancellationException("A newer model selection replaced preparation")) }
        return stamp
    }
    private val revocations = MutableStateFlow(0L)
    private val owners = LinkedHashMap<Job, Ticket>()
    private var experiment: Experiment? = null
    private inner class Experiment(val ticket: Ticket) : LocalAiExperimentAdmission {
        override fun ensureCurrent() = synchronized(lock) {
            check(experiment === this) { "Experimental request is no longer admitted" }
            validate(ticket)
            if (ticket.userEpoch != userEpoch) throw foregroundExit(ticket.epoch)
        }
        override fun confirmRetired() = synchronized(lock) {
            check(experiment === this)
            experiment = null
        }
    }

    /** Upgrade only the inherited foreground ticket, with no already queued foreign owner. */
    suspend fun reserveExperiment(): LocalAiExperimentAdmission? {
        currentCoroutineContext().ensureActive()
        val ticket = currentCoroutineContext()[Ticket] ?: return null
        return synchronized(lock) {
            validate(ticket)
            if (ticket.automatic || ticket.userEpoch != userEpoch || experiment != null ||
                owners.values.none { it === ticket } || owners.values.any { it !== ticket }) null
            else Experiment(ticket).also { experiment = it }
        }
    }

    private fun requireNoExperiment() {
        if (experiment != null) throw CancellationException("An experimental local pair is still active or retiring")
    }

    fun stop() {
        val cancelled = synchronized(lock) { paused = true; epoch++; revocations.value = epoch; pauseChanged(true); owners.keys.toList() }
        cancelled.forEach { it.cancel(CancellationException("Local AI stopped")) }
    }

    fun cancelForMemoryPressure() {
        val cancelled = synchronized(lock) { epoch++; revocations.value = epoch; owners.keys.toList() }
        cancelled.forEach { it.cancel(CancellationException("Local AI paused to free memory")) }
    }

    fun leaveForeground() {
        val (cancelled, reason) = synchronized(lock) {
            userEpoch++
            owners.filterValues { it === experiment?.ticket || (!it.automatic && it.background?.active() != true) }
                .keys.toList() to foregroundExit(epoch)
        }
        cancelled.forEach { it.cancel(reason) }
    }

    private fun foregroundExit(atEpoch: Long) = LocalAiForegroundExit(revocations.asStateFlow()) {
        synchronized(lock) { !paused && epoch == atEpoch }
    }

    suspend fun <T> operation(explicitUser: Boolean = false, automatic: Boolean = false, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val inherited = currentCoroutineContext()[Ticket]
        val background = currentCoroutineContext()[BackgroundResponsePermit]
        if (inherited != null) {
            synchronized(lock) { validate(inherited) }
            return block()
        }
        return coroutineScope {
            val owner = currentCoroutineContext()[Job]!!
            val (ticket, stalePreparations) = synchronized(lock) {
                requireNoExperiment()
                if (explicitUser) { preparationRevision++; paused = false; pauseChanged(false) }
                val stale = if (explicitUser) owners.filterValues { it.preparationRevision != null }.keys.toList() else emptyList()
                Ticket(epoch, userEpoch, automatic, background).also { validate(it); owners[owner] = it } to stale
            }
            stalePreparations.forEach { it.cancel(CancellationException("A newer explicit local request replaced preparation")) }
            try { withContext(ticket) { block() } }
            finally { synchronized(lock) { owners.remove(owner) } }
        }
    }

    /** A newer Stop/Home/memory revocation wins over an already queued selection. */
    fun reserveExplicitPreparation(): LocalAiPreparationAdmission = reservePreparation(null)
    fun reserveExplicitPreparation(stamp: PreparationStamp): LocalAiPreparationAdmission = reservePreparation(stamp)
    private fun reservePreparation(stamp: PreparationStamp?): LocalAiPreparationAdmission {
        val ticket = synchronized(lock) {
            if (stamp != null) {
                if (stamp.issuer !== preparationIssuer || stamp.consumed || stamp.epoch != epoch ||
                    stamp.userEpoch != userEpoch || stamp.revision != preparationRevision)
                    return LocalAiPreparationAdmission { throw CancellationException("The delayed model selection was revoked") }
                stamp.consumed = true
            } else preparationRevision++
            // Return a refused asynchronous admission rather than throwing on a UI click.
            if (experiment != null) return LocalAiPreparationAdmission {
                throw CancellationException("The experimental local pair must retire before preparation")
            }
            paused = false; pauseChanged(false)
            Ticket(epoch, userEpoch, false, null, stamp?.revision)
        }
        var consumed = false
        return LocalAiPreparationAdmission { block ->
            currentCoroutineContext().ensureActive()
            coroutineScope {
                val owner = currentCoroutineContext()[Job]!!
                synchronized(lock) {
                    check(!consumed) { "Preparation admission already used" }
                    consumed = true
                    validate(ticket); owners[owner] = ticket
                }
                try { withContext(ticket) { block() } }
                finally { synchronized(lock) { owners.remove(owner) } }
            }
        }
    }

    /** A delayed helper can continue only the foreground request that reserved it. */
    suspend fun <T> continueOperation(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val ticket = currentCoroutineContext()[Ticket]
            ?: throw CancellationException("Start a new request in the app to use Local AI assistance")
        synchronized(lock) { validate(ticket) }
        return block()
    }

    private fun validate(ticket: Ticket) {
        if (experiment?.let { it.ticket !== ticket } == true)
            throw CancellationException("An experimental local pair owns request admission")
        if (ticket.preparationRevision?.let { it != preparationRevision } == true)
            throw CancellationException("A newer explicit local request replaced preparation")
        if (paused || ticket.epoch != epoch)
            throw CancellationException("Local AI stopped; start a new local request to continue")
        if (!ticket.automatic && ticket.background?.active() != true && ticket.userEpoch != userEpoch) throw foregroundExit(ticket.epoch)
    }
}
