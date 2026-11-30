package com.plasticbuild.ripple

internal enum class OnlineHelpApproval { DENY, ONCE, CONVERSATION, ALWAYS }

/** Grants belong to this live conversation, never its stored history or another helper. */
internal class ConversationOnlineApproval {
    private var revision: Long? = null
    private val helpers = mutableSetOf<String>()
    fun allows(helper: String, currentRevision: Long): Boolean {
        refresh(currentRevision)
        return helper in helpers
    }
    fun grant(helper: String, currentRevision: Long) {
        refresh(currentRevision)
        helpers += helper
    }
    fun clear() { helpers.clear(); revision = null }
    private fun refresh(currentRevision: Long) {
        if (revision != currentRevision) { helpers.clear(); revision = currentRevision }
    }
}
