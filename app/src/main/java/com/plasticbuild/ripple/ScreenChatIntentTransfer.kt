package com.plasticbuild.ripple

import java.io.IOException
import java.util.UUID

/** One logical, user-authorized transfer. Transport wrappers and editor echoes are not turns. */
internal data class ScreenChatIntentPayload(val history: List<LumoMessage>, val draft: String,
    val id: String = UUID.randomUUID().toString()) {
    fun preparedHistory(): List<LumoMessage> {
        if (draft.length > 16_000) throw IOException("The unsent draft is too long. Nothing was transferred.")
        return ScreenChatContinuation.prepare(history)
    }
}
