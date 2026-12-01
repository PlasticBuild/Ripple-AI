package com.plasticbuild.ripple

import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Identity only: inherited by one conversation's native calls, never by another chat. */
internal class LocalInferenceConversationOwner : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LocalInferenceConversationOwner>
}

internal data class RetiredLocalSearch(val completion: Job, val worker: LocalVisionRuntime.RetirementWitness?)

internal object LocalSearchRetirement {
    /** Handles are captured before close. Joining never cancels a job, and never waits on unowned web IO. */
    suspend fun await(owners: List<RetiredLocalSearch>, timeoutMs: Long = 5_000L) {
        require(timeoutMs in 1..5_000L)
        currentCoroutineContext().ensureActive()
        val completed = withTimeoutOrNull(timeoutMs) { owners.map { it.completion }.joinAll(); true }
        currentCoroutineContext().ensureActive()
        if (completed != true) throw IOException("The previous local response is still stopping. Tap Retry before starting this selection.")
    }
}
