package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

internal object BraveWebsiteNative {
    suspend fun complete(context: Context, history: List<LumoMessage>, purpose: BraveWebsitePurpose,
        status: (String?) -> Unit, explicitSend: ChatRoutingSettings.ExplicitSend?, update: (String) -> Unit,
        onlineMediaMode: OnlineMediaMode? = null, authorizeOnlineMedia: (suspend () -> OnlineMediaMode?)? = null,
        mediaRequest: OnlineMediaRequest? = null, finalAnswerStyle: String = ""): String {
        val recovery = currentCoroutineContext()[AssistantRecoveryTransportCheck]
        recovery?.check()
        val last = history.lastOrNull()?.takeIf { it.role == "user" }
            ?: throw IOException("Write the question you want to send to Brave AI.")
        val conversationTurn = currentCoroutineContext()[BraveWebsiteConversationTurn]?.takeIf { it.matches(last) }
        val latestPhoto = BraveWebsitePhotoTurn.choose(last, currentCoroutineContext()[BraveWebsiteCaptureImage]?.attachment)
        val photoTurn = if (latestPhoto is BraveWebsitePhotoTurn.TextOnly && purpose == BraveWebsitePurpose.ANSWER &&
            conversationTurn != null && currentCoroutineContext()[BraveWebsiteReferencePhotoRequests] != null)
            BraveWebsitePhotoTurn.reference(history, conversationTurn.screenSeedMessageId) else latestPhoto
        val initialScreen = conversationTurn != null && conversationTurn.screenSeedMessageId == last.id
        if (photoTurn is BraveWebsitePhotoTurn.Refused) throw IOException(photoTurn.message)
        // Only the ordinary visible answer turn may carry a chat photo; helpers, research and translation stay text-only.
        if (photoTurn is BraveWebsitePhotoTurn.Photo && purpose != BraveWebsitePurpose.ANSWER)
            throw IOException("Brave AI sends photos only from your own chat message. Nothing was uploaded.")
        // Only a mounted visible chat installs this capability; headless or unrelated callers stop here.
        if (photoTurn is BraveWebsitePhotoTurn.Photo && currentCoroutineContext()[BraveWebsitePhotoRequests] == null)
            throw IOException("Open this chat in Ripple to send its photo to Brave AI. Your attachments remain in Ripple; nothing was uploaded.")
        val typed = last.displayText?.takeIf { it.isNotBlank() }
        val query = typed ?: if (photoTurn is BraveWebsitePhotoTurn.Photo) PHOTO_ONLY_QUESTION
            else throw IOException("Brave AI needs a visible question. Hidden app instructions were not sent.")
        val record = ProviderRecord("ask_brave", AskBraveBrowser.NAME, ProviderKind.BRAVE_WEBSITE, vision = false)
        fun recheck() { recovery?.check(); ChatRoutingSettings.requireAllowed(context, record, explicitSend) }
        recheck(); currentCoroutineContext().ensureActive(); DeviceConnectivity.requireOnline(context, "Brave AI website")
        // Earlier turns contribute visible text; one owned user-photo reference is resolved separately.
        val visible = history.dropLast(1).filterNot { it.id.startsWith("summary-") }.mapNotNull { item -> item.displayText?.takeIf { it.isNotBlank() && item.role in setOf("user", "assistant") }
            ?.let { BraveVisibleMessage(item.role, it, item.attachments.isNotEmpty()) } }
        // One request-owned photo choice, shared with any helper of the same turn.
        val media = mediaRequest ?: OnlineMediaRequest(context, onlineMediaMode, authorizeOnlineMedia)
        status(BraveWebsiteProgressPhase.PREPARING.message)
        // The current turn's attachment state selects tool-catalog detail only; it uploads nothing.
        val reply = try { withContext(BraveWebsiteProgress { phase -> status(phase.message) } +
            BraveWebsiteTurnAttachments(last.attachments.isNotEmpty() || photoTurn is BraveWebsitePhotoTurn.Reference) +
            BraveWebsiteInitialScreenTurn(initialScreen) +
            WebsiteFinalAnswerStyle(if (purpose == BraveWebsitePurpose.ANSWER) finalAnswerStyle else "")) {
            when (photoTurn) {
                is BraveWebsitePhotoTurn.Capture -> {
                    if (GhostOnlinePolicy.active()) throw IOException("Original screen crops stay on this device in Ghost. Use Local AI or a text-only Brave question.")
                    PrivacyProcessing.guard(context) {
                        val resolved = media.resolvePhotos()
                        if (resolved != OnlineMediaMode.ERASE_METADATA)
                            throw IOException("Local description keeps the crop on this device. Use Local AI or a text-only Brave question.")
                        currentCoroutineContext().ensureActive(); recheck()
                        val upload = BraveCaptureImagePreparation.prepare(context, photoTurn.attachment)
                        try { BraveWebsiteCaptureConsent.afterResolved(context, upload, resolved) {
                            BraveWebsiteImageRequests.request(query, upload, ::recheck)
                        } } finally { upload.close() }
                    }
                }
                is BraveWebsitePhotoTurn.Photo, is BraveWebsitePhotoTurn.Reference -> PrivacyProcessing.guard(context) {
                    val reference = photoTurn is BraveWebsitePhotoTurn.Reference
                    val attachment = if (photoTurn is BraveWebsitePhotoTurn.Photo) photoTurn.attachment
                        else (photoTurn as BraveWebsitePhotoTurn.Reference).attachment
                    // Ghost always resolves LOCAL_DESCRIPTION after its own approval; it never uploads.
                    val resolved = media.resolvePhotos()
                    currentCoroutineContext().ensureActive(); recheck()
                    if (resolved == OnlineMediaMode.ERASE_METADATA && !GhostOnlinePolicy.active()) {
                        val upload = BraveCaptureImagePreparation.prepare(context, attachment)
                        try { BraveWebsiteCaptureConsent.afterResolved(context, upload, resolved) {
                            if (reference) BraveWebsiteTextSend.run {
                                BraveWebsiteReferencePhotoRequests.request(query, visible, upload, ::recheck)
                            } else BraveWebsitePhotoRequests.request(query, visible, upload, ::recheck)
                        } } finally { upload.close() }
                    } else {
                        val summary = BraveWebsitePhotoDescription.describe(context, last, attachment)
                        currentCoroutineContext().ensureActive(); recheck()
                        BraveWebsiteTextSend.run { BraveWebsiteRequests.request(
                            BraveWebsitePhotoDescription.query(typed, summary), visible, purpose, ::recheck) }
                    }
                }
                else -> BraveWebsiteTextSend.run { BraveWebsiteRequests.request(query, visible, purpose, ::recheck) }
            }
        } } finally { status(null) }
        currentCoroutineContext().ensureActive(); recheck()
        val proposal = if ((photoTurn is BraveWebsitePhotoTurn.TextOnly || photoTurn is BraveWebsitePhotoTurn.Reference) &&
            purpose == BraveWebsitePurpose.ANSWER) BraveWebsiteToolRequests.parse(reply.text) else null
        val native = if (proposal == null) reply.nativeText() else "Brave AI proposed a ${proposal.name.key} operation. Review it below; nothing has run."
        update(native)
        return native
    }

    /** Visible default when a photo is sent without words; shown in the review and typed into the page. */
    const val PHOTO_ONLY_QUESTION = "What is in this photo?"
}

/** Description-only Brave photo turns (Ghost, or a Local description choice). The photo stays on the
 * device; Brave receives a clearly labelled, possibly inaccurate on-device summary as visible text. */
internal object BraveWebsitePhotoDescription {
    suspend fun describe(context: Context, last: LumoMessage, attachment: LumoAttachment): String {
        val single = last.copy(attachments = listOf(attachment.copy(document = null)))
        val prepared = OnlineMediaProcessing.prepare(context, listOf(single), "", OnlineMediaMode.LOCAL_DESCRIPTION)
        return summary(prepared.history.lastOrNull()?.text.orEmpty())
            ?: throw IOException("Local AI could not describe this photo. The photo was not sent to Brave AI.")
    }

    /** Extracts the on-device summary record written by [PrivacyAttachmentSanitizer]; never raw protocol text. */
    fun summary(text: String): String? = text.lineSequence().mapNotNull { line ->
        runCatching { org.json.JSONObject(line.trim()) }.getOrNull()
            ?.takeIf { it.optString("type") == "local_attachment_summary" && !it.optBoolean("original_uploaded", true) }
            ?.optString("summary")?.trim()?.takeIf { it.isNotEmpty() }
    }.firstOrNull()

    fun query(typed: String?, summary: String): String =
        (typed ?: BraveWebsiteNative.PHOTO_ONLY_QUESTION) + "\n\n" +
            "On-device summary of my photo (the photo itself was not uploaded; this summary may be inaccurate): " + summary.take(1_000)
}

/** Validation only. The eventual current user Send re-enters the existing local parser/approval pipeline. */
internal object BraveNativeToolReview {
    fun supported(context: Context, proposal: BraveToolRequest, sources: List<LumoAttachment>): Boolean = runCatching {
        when (proposal.name) {
            BraveToolName.PDF -> AssistantPdfTools.decide(context, proposal.request, sources) is AssistantPdfTools.Decision.Run ||
                LocalPdfTool.parse(proposal.request)?.let { LocalPdfTool.handles(proposal.request, sources.any { it.pdf != null }) } == true
            BraveToolName.TEXT -> LocalUtilitySettings.enabled(context) && AssistantLocalUtilities.decide(context, proposal.request) is AssistantLocalUtilities.Decision.Run
            BraveToolName.FILE -> LocalUtilitySettings.enabled(context) && AssistantFileUtilities.decide(proposal.request, sources) is AssistantFileUtilities.Decision.Run
            BraveToolName.IMAGE -> LocalUtilitySettings.enabled(context) && AssistantImageUtilities.decide(proposal.request, sources) is AssistantImageUtilities.Decision.Run
        }
    }.getOrDefault(false)
}
