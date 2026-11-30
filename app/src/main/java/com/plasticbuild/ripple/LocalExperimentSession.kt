package com.plasticbuild.ripple

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Per-operation recovery barrier; this does not grant online permission or manufacture proof. */
internal class LocalExperimentRecovery {
    // 0 ordinary/not started, 1 exclusive pair pending, 2 both deaths + gate retirement confirmed.
    private val phase = AtomicInteger(0)
    private val answerFailure = AtomicReference<RustInferenceWorkerFailure?>(null)
    fun started() { check(phase.compareAndSet(0, 1)) }
    fun blocksRecovery(): Boolean = phase.get() == 1
    fun recordAnswerFailure(failure: RustInferenceWorkerFailure) {
        // Called only around the answer endpoint's GENERATE, never tasker or PREPARE.
        answerFailure.compareAndSet(null, failure)
    }
    fun dualRetired() { check(phase.compareAndSet(1, 2)) }
    suspend fun correlate(failure: RustInferenceWorkerFailure, request: Long): Throwable {
        currentCoroutineContext().ensureActive()
        // Keep the actual authenticated kind/terminal/proof and owner. No deadline is inferred.
        return if (phase.get() == 2 && answerFailure.get() === failure && request > 0 && failure.ownerToken == request)
            LocalInferenceFailure.fromCurrentWorker(failure, request) else failure
    }
}

/** Closed endpoints owned by one admitted foreground turn; neither may select another model. */
internal interface LocalExperimentTasker {
    suspend fun classify(): AutomaticTaskDecision
    fun cancel()
    suspend fun closeAndProveDead()
}
internal interface LocalExperimentAnswer {
    suspend fun prepare()
    suspend fun answer(): String
    fun cancel()
    suspend fun closeAndProveDead()
}

/** A routing hint never grants tools. Both cancellation signals precede either cleanup wait. */
internal object LocalExperimentSession {
    suspend fun run(tasker: LocalExperimentTasker, answer: LocalExperimentAnswer,
        checkCurrent: () -> Unit, beforeAnswer: suspend () -> Unit, retired: () -> Unit): String = coroutineScope {
        var primary: Throwable? = null
        val classification = async(start = CoroutineStart.LAZY) { checkCurrent(); tasker.classify() }
        val preparation = async(start = CoroutineStart.LAZY) { checkCurrent(); answer.prepare(); checkCurrent() }
        try {
            checkCurrent()
            classification.start()
            preparation.start()
            val decision = classification.await()
            checkCurrent()
            check(decision.context == AutomaticAppContext.NONE) {
                "This experimental mode supports plain text answers only. No tool was started or answer generated."
            }
            // A terminal CPU result is not sufficient: its exact process must be dead.
            tasker.closeAndProveDead()
            checkCurrent()
            preparation.await()
            checkCurrent()
            beforeAnswer()
            checkCurrent()
            answer.answer().also { checkCurrent() }
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            withContext(NonCancellable) {
                val failures = ArrayList<Throwable>()
                // Independent signals, before joins. A failed first cleanup cannot skip the second.
                try { tasker.cancel() } catch (failure: Throwable) { failures += failure }
                try { answer.cancel() } catch (failure: Throwable) { failures += failure }
                classification.cancel(); preparation.cancel()
                try { tasker.closeAndProveDead() } catch (failure: Throwable) { failures += failure }
                try { answer.closeAndProveDead() } catch (failure: Throwable) { failures += failure }
                classification.join(); preparation.join()
                if (failures.isEmpty()) retired()
                else {
                    val failure = IllegalStateException("Experimental local model retirement is unconfirmed; restart Ripple before more local work.")
                    failures.forEach(failure::addSuppressed)
                    val original = primary
                    if (original != null) original.addSuppressed(failure) else throw failure
                }
            }
        }
    }
}
