package com.plasticbuild.ripple

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Called ONLY while LocalVisionRuntime's existing model mutex is held. */
internal class LocalExclusiveResidentGate {
    interface Owner {
        fun cancel()
        /** Return only after the dedicated process has died (not a result/close acknowledgement). */
        suspend fun closeAndProveDeath()
    }
    @Volatile private var held: Owner? = null
    fun cancel() { held?.cancel() }
    suspend fun retirePending() {
        val owner = held ?: return
        withContext(NonCancellable) { owner.closeAndProveDeath() }
        check(held === owner)
        held = null
    }
    suspend fun <T> use(owner: Owner, block: suspend () -> T): T {
        check(held == null) { "Another local model has not finished releasing memory." }
        held = owner
        var failure: Throwable? = null
        try { return block() }
        catch (error: Throwable) { failure = error; throw error }
        finally {
            try { retirePending() }
            catch (retirement: Throwable) {
                // Retain this owner until a later joined retry proves death. Never admit chat past it.
                if (failure != null) failure.addSuppressed(retirement) else throw retirement
            }
        }
    }
}
