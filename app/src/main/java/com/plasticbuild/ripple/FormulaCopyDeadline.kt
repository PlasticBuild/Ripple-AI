package com.plasticbuild.ripple

import com.plasticbuild.ripple.formula.FormulaCancellation
import com.plasticbuild.ripple.formula.FormulaFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** A formula deadline cancels only its joined attempt; caller Stop still cancels the copy. */
internal object FormulaCopyDeadline {
    suspend fun read(cancellation: FormulaCancellation, work: suspend () -> String): String = try {
        coroutineScope {
            val attempt = currentCoroutineContext().job
            val wake = cancellation.onCancel { attempt.cancel(CancellationException("Formula attempt stopped")) }
            try {
                currentCoroutineContext().ensureActive()
                cancellation.check()
                val value = work()
                cancellation.check()
                if (value.isBlank()) throw FormulaFailure(FormulaFailure.Code.EMPTY_RESULT)
                value
            } finally {
                wake.close()
            }
        }
    } catch (stopped: CancellationException) {
        // coroutineScope has joined its IO/native children before reaching this parent.
        currentCoroutineContext().ensureActive()
        try {
            cancellation.check()
        } catch (failure: FormulaFailure) {
            if (failure.code == FormulaFailure.Code.TIMEOUT) throw failure
        }
        throw stopped
    } catch (failure: FormulaFailure) {
        currentCoroutineContext().ensureActive()
        if (failure.code == FormulaFailure.Code.CANCELLED || failure.code == FormulaFailure.Code.STALE_OWNER)
            throw CancellationException("Formula attempt no longer owns the copy").apply { initCause(failure) }
        throw failure
    }
}
