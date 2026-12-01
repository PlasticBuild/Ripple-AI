package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

/** A pending archive is a storage state, never a destination for the current selection. */
internal object ScreenChatPreparation {
    suspend fun prepare(stillCurrent: () -> Boolean, create: () -> String?): String? = withContext(Dispatchers.Main.immediate) {
        suspend fun validate() {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) throw CancellationException("Screen selection owner changed")
        }
        try {
            withTimeout(35_000) {
                validate()
                LumoSupport.awaitRetiredSearchArchives()
                validate()
                val first = create()
                if (first != LumoSupport.PENDING_ARCHIVE_URL) return@withTimeout first
                // create() may retire one of the three existing owners. Wait for
                // that exact save, then prepare the still-current input once.
                LumoSupport.awaitRetiredSearchArchives()
                validate()
                val next = create()
                if (next == LumoSupport.PENDING_ARCHIVE_URL)
                    throw IOException("A screen chat is still waiting to save. Your selection is kept; retry when saving finishes.")
                next
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Saving the previous screen chat is taking longer than expected. Your selection is kept; retry when saving finishes.", timeout)
        }
    }
}
