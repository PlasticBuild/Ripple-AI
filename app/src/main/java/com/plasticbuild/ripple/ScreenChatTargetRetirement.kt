package com.plasticbuild.ripple

import android.content.Context
import java.io.IOException

/** A replaced agent owns a registry slot and possibly an unsaved chat. Retire that
 * exact owner before admitting a new one, leaving other prepared agents intact.
 */
internal object ScreenChatTargetRetirement {
    suspend fun retire(context: Context, targetUrl: String?, sourceUrl: String?, onRetired: (String) -> Unit) {
        if (targetUrl == null || targetUrl == sourceUrl) return
        LumoSupport.conversation(targetUrl)?.let { target ->
            if (target.mediaConsentPending || target.stagedAttachments.isNotEmpty() || target.queuedMessages.isNotEmpty() ||
                target.editingMessageId != null || target.queuedMessageEditId != null ||
                ChatAttachmentOperations.state.value[targetUrl]?.busy == true)
                throw IOException("Finish pending edits or attachments in the destination chat before replacing it.")
        }
        val retired = LumoSupport.retireSearchConversations(listOf(targetUrl))
        // Remove the dead route before any suspension. Failed archives stay in
        // LumoSupport's recoverable queue; they must not leave a closed UI owner.
        onRetired(targetUrl)
        LumoSupport.awaitRetiredSearchConversations(context, retired)
        LumoSupport.awaitRetiredSearchArchives()
    }
}
