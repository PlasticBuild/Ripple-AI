package com.plasticbuild.ripple

import java.io.IOException
import java.util.UUID

/** Combining only prepares a new conversation. It never sends a turn or changes a source. */
internal object ChatHistoryMerge {
    fun prepare(chats: List<StoredLumoChat>, owner: WorkspaceId, now: Long = System.currentTimeMillis()): StoredLumoChat {
        if (chats.size !in 2..20 || chats.map { it.id }.distinct().size != chats.size)
            throw IOException("Select between 2 and 20 different chats to merge.")
        if (chats.any { it.workspaceId != owner || it.ghost }) throw IOException("The selected chats belong to another workspace.")
        if (chats.sumOf { it.messages.size } > 80) throw IOException("These chats contain more than 80 messages. Select fewer chats.")
        val attachmentBytes = chats.sumOf { chat -> (chat.messages.flatMap { it.attachments } + chat.draftAttachments).sumOf { attachment ->
            attachment.images.sumOf { it.jpeg.length.toLong() * 2L } + (attachment.pdf?.size ?: 0) + (attachment.document?.size ?: 0) + (attachment.text?.length ?: 0) * 2L
        } }
        if (attachmentBytes > 24L * 1024 * 1024) throw IOException("These chats contain too many attachments to merge together. Select fewer chats.")
        val seen = mutableSetOf<String>()
        val ordered = chats.sortedWith(compareBy<StoredLumoChat> { it.createdAt }.thenBy { it.id })
        val messages = ordered.flatMap { it.messages }.map { message ->
            val id = if (seen.add(message.id)) message.id else UUID.randomUUID().toString().also(seen::add)
            // Old task plans are bound to their original chat and must never replay in a copy.
            message.copy(id = id, taskPlan = null, taskPlanTaskId = null)
        }
        val pending = ordered.flatMap { it.draftAttachments }
        if (pending.size > 6) throw IOException("These drafts contain more than 6 pending attachments. Select fewer chats.")
        val draft = ordered.map { it.draft }.filter { it.isNotBlank() }.joinToString("\n\n")
        if (draft.length > 16000) throw IOException("The combined drafts are too long. Shorten them or select fewer chats.")
        return StoredLumoChat(UUID.randomUUID().toString(), "Merged conversation", now, now, messages, draft,
            provider = ordered.last().provider, origin = ChatOrigin.APP, workspaceId = owner,
            noLearning = chats.any { it.noLearning }, mergedFrom = ordered.map { it.id }, draftAttachments = pending)
    }
}
