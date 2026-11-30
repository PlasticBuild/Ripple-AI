package com.plasticbuild.ripple

/** A saved chat belongs to one invocation, never to the next power-button request. */
internal data class AssistantInvocationState(val trustedId: String?, val restoring: Boolean, val chat: String?) {
    companion object {
        fun resolve(incomingId: String?, savedId: String?, savedChat: String?,
            accepts: (String?) -> Boolean, chatExists: (String) -> Boolean): AssistantInvocationState {
            val accepted = incomingId?.takeIf(accepts) ?: savedId?.takeIf(accepts)
            val restoring = accepted != null && accepted == savedId
            return AssistantInvocationState(accepted, restoring,
                savedChat?.takeIf { restoring && chatExists(it) })
        }
    }
}
