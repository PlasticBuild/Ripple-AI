package com.plasticbuild.ripple

import java.io.IOException

/** Ephemeral projection created only by the committed CTS Continue gesture.
 * The displayed/persisted transcript remains unchanged. The one original crop
 * is attached to the new website's current turn alongside its visible context.
 */
internal class DuckAiScreenContinuation private constructor(
    private val original: List<LumoMessage>,
    val outgoing: List<LumoMessage>,
    val photo: LumoAttachment?,
) {
    fun project(history: List<LumoMessage>): List<LumoMessage> = if (matches(history)) outgoing else history
    private fun matches(history: List<LumoMessage>): Boolean = history.size == original.size && original.zip(history).all { (before, after) ->
        before.copy(request = null, attachments = emptyList()) == after.copy(request = null, attachments = emptyList()) &&
            before.attachments.size == after.attachments.size && before.attachments.zip(after.attachments).all { (a, b) -> a === b }
    }

    companion object {
        fun prepare(history: List<LumoMessage>, seedId: String?): DuckAiScreenContinuation {
            val seed = history.firstOrNull()?.takeIf { it.role == "user" && it.id == seedId }
                ?: throw IOException("The original screen selection is unavailable. Your messages stay in the original chat.")
            if (history.last().role != "user" || history.size > 80)
                throw IOException("This screen conversation cannot be continued unchanged.")
            val photo = DuckAiWebsiteInput.photo(seed)
            if (seed.attachments.isNotEmpty() && photo == null || history.drop(1).any { it.attachments.isNotEmpty() })
                throw IOException("Duck.ai can continue this screen chat with its one original crop. Other files or photos remain in the original chat; nothing was transferred.")
            val outgoing = history.mapIndexed { index, item ->
                val display = item.displayText?.takeIf(String::isNotBlank)
                    ?: if (index == 0 && photo != null) DuckAiWebsiteNative.PHOTO_ONLY_QUESTION else null
                item.copy(text = display.orEmpty(), displayText = display,
                    attachments = if (index == history.lastIndex && photo != null) listOf(photo) else emptyList())
            }
            // Reject hidden/oversized text and summaries
            // using the same exact website input contract before source commit.
            DuckAiWebsiteInput.seed(DuckAiWebsiteInput.visible(outgoing, currentPhoto = photo != null))
            return DuckAiScreenContinuation(history.toList(), outgoing, photo)
        }
    }
}
