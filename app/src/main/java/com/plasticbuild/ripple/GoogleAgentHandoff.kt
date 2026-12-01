package com.plasticbuild.ripple

import java.io.IOException

/** Opening a destination never consumes the held source intent. Only its exact mounted
 * browser can adopt that intent; preparation may stop the source only after that proof.
 */
internal object GoogleAgentHandoff {
    const val OPEN_TIMEOUT_MILLIS = 5_000L

    /** The immutable selection launch route can be /imghp; only the live document
     * must already be a supported Google result. Other mount/session guards stay at the caller. */
    fun mountedRouteReady(startRoute: String?, selectionOwned: Boolean, currentPage: String?): Boolean =
        !startRoute.isNullOrBlank() && selectionOwned && GoogleAiPage.googlePage(currentPage)

    suspend fun transfer(
        validateSelection: () -> Unit,
        previewSource: () -> List<LumoMessage>,
        openDestination: suspend () -> GoogleAiSearchState,
        mounted: (GoogleAiSearchState) -> Boolean,
        prepareSource: suspend () -> ScreenChatIntentPayload,
        commitSource: (ScreenChatIntentPayload) -> Boolean,
        originalSeedId: String? = null,
        review: AgentTransferReview? = null,
    ): Boolean {
        fun checkAttachments(history: List<LumoMessage>) {
            if (history.any { it.id != originalSeedId && it.attachments.isNotEmpty() })
                throw IOException("Google cannot receive additional images or documents from this chat. Your messages are kept. Choose New chat with the original selection instead.")
        }
        validateSelection()
        // Refuse provider limits before opening anything or stopping the source.
        val originalPreview = previewSource()
        val preview = review?.apply(originalPreview) ?: originalPreview
        checkAttachments(preview)
        GoogleAiPage.continuation(ScreenChatContinuation.prepare(preview))
        val destination = openDestination()
        fun validateDestination() {
            validateSelection()
            if (!mounted(destination)) throw IOException("Google did not open for this selection. Your messages are kept in the original chat.")
        }
        validateDestination()
        if (destination.hasExplicitFollowupIntent)
            throw IOException("Google changed while opening. Your messages are kept in the original chat.")
        val sourcePreview = previewSource()
        val currentPreview = review?.apply(sourcePreview) ?: sourcePreview
        checkAttachments(currentPreview)
        destination.canAcceptContinuation(currentPreview)?.let { throw IOException(it) }
        val payload = prepareSource()
        val outgoing = review?.apply(payload.history) ?: payload.history
        validateDestination()
        checkAttachments(outgoing)
        destination.canAcceptContinuation(outgoing)?.let { throw IOException(it) }
        return destination.continueWith(outgoing, retainedDraft = payload.draft, acceptIntent = {
            // No suspension between the last owner check and the exact source claim.
            val current = try { validateDestination(); true } catch (_: IOException) { false }
            current && commitSource(payload)
        })
    }
}
