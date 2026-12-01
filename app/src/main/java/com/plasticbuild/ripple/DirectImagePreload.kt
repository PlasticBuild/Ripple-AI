package com.plasticbuild.ripple

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A local preparation is never permission to upload an unseen selection. */
internal object DirectImagePreload {
    fun canPrepareGoogle(backgroundAllowed: Boolean, selectedGoogle: Boolean,
        alreadyPrepared: Boolean, ownerCurrent: Boolean): Boolean =
        backgroundAllowed && !selectedGoogle && !alreadyPrepared && ownerCurrent

    /** Local JPEG preparation cannot create a hidden network page. Existing owned pages may remain. */
    fun mayMountGoogle(selectedGoogle: Boolean, directBackgroundAllowed: Boolean,
        existingBrowserOwned: Boolean, routeOwnerCurrent: Boolean): Boolean =
        routeOwnerCurrent && (selectedGoogle || directBackgroundAllowed || existingBrowserOwned)

    /** Adopt only into the exact live owner. Cancellation/late completion closes its private JPEG. */
    suspend fun <T : AutoCloseable> prepare(current: () -> Boolean, prepare: suspend () -> T,
        adopt: (T) -> Unit): Boolean {
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        val prepared = prepare()
        var adopted = false
        try {
            currentCoroutineContext().ensureActive()
            if (!current()) return false
            adopt(prepared)
            adopted = true
            return true
        } finally { if (!adopted) prepared.close() }
    }
}
