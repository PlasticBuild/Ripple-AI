package com.plasticbuild.ripple

import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Open only the owned blank renderer before waiting for Gecko's extension startup.
 * No entry navigation or visual publication occurs until the current request gate ACKs. */
internal object InlineDocumentStartup {
    suspend fun start(
        mayProceed: () -> Boolean,
        openOwnedBlank: () -> Unit,
        arm: suspend () -> Boolean,
        loadAfterArm: () -> Unit,
    ): Boolean {
        coroutineContext.ensureActive()
        if (!mayProceed()) return false
        openOwnedBlank()
        coroutineContext.ensureActive()
        if (!mayProceed()) return false
        if (!arm()) return false
        coroutineContext.ensureActive()
        if (!mayProceed()) return false
        loadAfterArm()
        return true
    }
}
