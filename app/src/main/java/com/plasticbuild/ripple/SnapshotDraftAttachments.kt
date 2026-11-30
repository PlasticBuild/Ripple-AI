package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.runtime.snapshotFlow
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.io.IOException

/** An explicit gallery attachment fills the current draft and never submits an AI request. */
internal object SnapshotDraftAttachments {
    const val MAX_PENDING = 6

    suspend fun addHome(context: Context, ids: Collection<String>): Boolean {
        val target = LumoSupport.homeUrl(context)
        withTimeout(15_000) { snapshotFlow { LumoSupport.homeLoading }.first { !it } }
        if (!LumoSupport.isHomeConversation(target)) throw IOException("Your chat changed. Attach these snapshots again.")
        val conversation = LumoSupport.conversation(target)
            ?: throw IOException("Open a chat before attaching snapshots.")
        return stage(conversation, ids, accept = {
            LumoSupport.isHomeConversation(target) && LumoSupport.conversation(target) === conversation
        }) { id ->
            if (conversation.ghost) {
                // A private draft needs decoded pixels, not the gallery's durable share copy.
                val bitmap = SnapshotStore.loadImage(context, id, maxDimension = 1600)
                    ?: throw IOException("A selected snapshot is no longer available.")
                try { LumoAttachments.fromBitmap(bitmap, "Snapshot") } finally { bitmap.recycle() }
            } else {
                val uri = SnapshotStore.exportForShare(context, id)
                    ?: throw IOException("A selected snapshot is no longer available.")
                LumoAttachments.read(context.applicationContext ?: context, uri)
            }
        }
    }

    internal suspend fun stage(conversation: LumoConversation, ids: Collection<String>,
        accept: () -> Boolean = { true }, prepare: suspend (String) -> LumoAttachment): Boolean {
        val selected = ids.distinct()
        if (selected.isEmpty()) return false
        if (conversation.busy) throw IOException("Wait for your chat to finish before attaching snapshots.")
        if (selected.size + conversation.stagedAttachments.size > MAX_PENDING)
            throw IOException("You can keep up to six pending attachments. Send or remove some before adding these snapshots.")
        val used = conversation.messages.sumOf { message -> message.attachments.sumOf { it.bytes.toLong() } } +
            conversation.stagedAttachments.sumOf { it.bytes.toLong() }
        val remaining = (24L * 1024L * 1024L - used).coerceAtLeast(0L)
        // Decode and validate the full batch before publishing any pending photo.
        // The conversation owns Stop/generation checks and the final six-file/24 MB boundary.
        return conversation.stageAttachmentBatch(accept) {
            val prepared = ArrayList<LumoAttachment>()
            var preparedBytes = 0L
            try {
                for (id in selected) {
                    currentCoroutineContext().ensureActive()
                    val photo = prepare(id)
                    if (preparedBytes + photo.bytes > remaining) {
                        photo.discard()
                        throw IOException("This chat has reached its attachment limit. Send fewer photos or start a new chat.")
                    }
                    prepared += photo
                    preparedBytes += photo.bytes
                }
                prepared
            } catch (failure: Throwable) {
                prepared.forEach(LumoAttachment::discard)
                throw failure
            }
        }.also { if (!it) throw IOException(conversation.error ?: "Your chat changed. Attach these snapshots again.") }
    }
}
