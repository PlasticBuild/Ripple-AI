package com.plasticbuild.ripple

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import java.io.IOException
import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Installed only by the original CTS image turn, for that exact attachment object. */
internal class BraveWebsiteCaptureImage(val attachment: LumoAttachment) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteCaptureImage>
}

internal object BraveCaptureImagePreparation {
    /** Uploads only the app's re-encoded JPEG copy; an imported original in [LumoAttachment.document] is never used. */
    suspend fun prepare(context: Context, attachment: LumoAttachment): DirectImageUpload {
        require(attachment.images.size == 1 && attachment.text == null && attachment.pdf == null &&
            (attachment.document == null || attachment.document.mime.startsWith("image/")))
        val jpeg = attachment.images.single().jpeg
        if (jpeg.length !in 1..4_194_304) throw IOException("Select a smaller area to upload to Brave AI.")
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val bytes = try { Base64.decode(jpeg, Base64.DEFAULT) }
                catch (_: IllegalArgumentException) { throw IOException("This photo could not be prepared. Attach it again.") }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..1600 || bounds.outHeight !in 1..1600) throw IOException("This capture is unavailable. Select it again.")
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IOException("This capture could not be prepared.")
            try { DirectImageUpload.prepare(context, bitmap, AskBraveBrowser.NAME, revision = 0) }
            finally { bitmap.recycle() }
        }
    }
}

/** A mounted native transcript owns the browser; image bytes cannot create a headless browser. */
internal class BraveWebsiteImageRequests(val send: suspend (String, DirectImageUpload, () -> Unit) -> BraveWebsiteReply) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteImageRequests> {
        suspend fun request(query: String, image: DirectImageUpload, recheck: () -> Unit): BraveWebsiteReply =
            (currentCoroutineContext()[Key] ?: throw IOException("Open this selected area in Ripple's Brave AI chat to upload it.")).send(query, image, recheck)
    }
}

/** Installed only by a mounted visible chat transcript; carries the latest turn's one photo. */
internal class BraveWebsitePhotoRequests(val send: suspend (String, List<BraveVisibleMessage>, DirectImageUpload, () -> Unit) -> BraveWebsiteReply) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsitePhotoRequests> {
        suspend fun request(query: String, history: List<BraveVisibleMessage>, image: DirectImageUpload, recheck: () -> Unit): BraveWebsiteReply =
            (currentCoroutineContext()[Key] ?: throw IOException("Open this chat in Ripple to upload its photo to Brave AI.")).send(query, history, image, recheck)
    }
}

/** Exact identity of the visible conversation turn; never a browser or upload permission. */
internal class BraveWebsiteConversationTurn(val userMessageId: String, val screenSeedMessageId: String?) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteConversationTurn>
    fun matches(message: LumoMessage) = message.role == "user" && message.id == userMessageId
}

/** Set by the native boundary after matching the current message to its conversation seed. */
internal class BraveWebsiteInitialScreenTurn(val initial: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteInitialScreenTurn>
}

/** A mounted visible conversation may send one retained user photo with its current ANSWER turn. */
internal class BraveWebsiteReferencePhotoRequests(val send: suspend (String, List<BraveVisibleMessage>, DirectImageUpload, () -> Unit) -> BraveWebsiteReply) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteReferencePhotoRequests> {
        suspend fun request(query: String, history: List<BraveVisibleMessage>, image: DirectImageUpload, recheck: () -> Unit): BraveWebsiteReply =
            (currentCoroutineContext()[Key] ?: throw IOException("Open this chat in Ripple to use its photo context.")).send(query, history, image, recheck)
    }
}

/** Which current or retained user photo, if any, a Brave website turn may upload. Pure; unit-tested. */
internal object BraveWebsitePhotoTurn {
    sealed interface Choice
    data object TextOnly : Choice
    /** The original CTS crop: identity-bound, crop only, no prior history. */
    data class Capture(val attachment: LumoAttachment) : Choice
    /** An ordinary chat photo. Its re-encoded JPEG preview is uploaded; [LumoAttachment.document] (the
     * imported original, e.g. HEIC with metadata) is never read for upload. */
    data class Photo(val attachment: LumoAttachment) : Choice
    /** Retained user source for a later visible question; keeps ordinary ANSWER tool review. */
    data class Reference(val attachment: LumoAttachment) : Choice
    data class Refused(val message: String) : Choice

    fun reference(history: List<LumoMessage>, seedId: String?): Choice {
        val last = history.lastOrNull()?.takeIf { it.role == "user" } ?: return TextOnly
        if (last.attachments.isNotEmpty() || last.displayText.isNullOrBlank()) return TextOnly
        val photos = history.dropLast(1).filter { it.role == "user" }.flatMap { message ->
            message.attachments.filter { it.images.isNotEmpty() && it.text == null && it.pdf == null &&
                (it.document == null || it.document.mime.startsWith("image/")) &&
                !VisualAppearanceCard.isCard(it) && !OnlineEvidenceCard.isCard(it) }.map { message.id to it }
        }
        fun single(candidate: LumoAttachment?) = candidate?.takeIf { it.images.size == 1 }?.let(::Reference) ?: TextOnly
        if (photos.size == 1) return single(photos.single().second)
        val explicitFirst = Regex("\\b(?:original|first)\\s+(?:(?:shared|uploaded|attached|screen)\\s+)?(?:photo|image|picture|capture|screenshot)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(last.displayText.orEmpty())
        if (!explicitFirst) return TextOnly // Multiple sources never imply a guessed/all-history upload.
        val seed = photos.filter { it.first == seedId }
        return single(if (seedId != null) seed.singleOrNull()?.second else photos.firstOrNull()?.second)
    }

    fun choose(last: LumoMessage, capture: LumoAttachment?): Choice {
        if (last.attachments.isEmpty()) return TextOnly
        val single = last.attachments.singleOrNull()
        if (single != null && capture != null && single === capture && single.images.size == 1 &&
            single.text == null && single.pdf == null && single.document == null) return Capture(single)
        if (single != null && single.images.size == 1 && single.text == null && single.pdf == null &&
            (single.document == null || single.document.mime.startsWith("image/"))) return Photo(single)
        return Refused(if (last.attachments.size > 1 || single?.images?.size?.let { it > 1 } == true)
            "Brave AI accepts one photo per message. Your attachments remain in Ripple. Send one photo, or remove the extra attachments; nothing was uploaded."
            else "Brave AI's website accepts one photo per message, not files. Your attachments remain in Ripple. Run a local file tool, or remove this turn's attachments before retrying; nothing was uploaded.")
    }
}

/** One exact prepared crop after the native photo-sharing boundary has resolved ERASE_METADATA.
 * This cannot authorize another upload, prior history, Ghost, or a later request. */
internal class BraveWebsiteCaptureConsent private constructor(
    private val context: Context, private val image: DirectImageUpload, private val owner: Job,
) : AbstractCoroutineContextElement(Key) {
    private val closed = AtomicBoolean(false)
    private val revoked = AtomicBoolean(false)
    private val claimed = AtomicBoolean(false)
    private fun snapshot() = listOf(OnlineMediaSettings.mode(context), OnlineMediaSettings.askEveryTime(context),
        PrivacyProcessingSettings.enabled(context), AssistantHelpSettings.askBeforeOnline(context),
        AssistantHelpSettings.consentRevision(context))
    private val initial = snapshot()
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in OnlineMediaSettings.keys || key == AssistantHelpSettings.ASK_ONLINE_KEY ||
            key == AssistantHelpSettings.CONSENT_REVISION_KEY) {
            revoked.set(true)
            owner.cancel(CancellationException("Photo sharing settings changed. Send the selected area again."))
        }
    }
    internal fun requireCurrent(candidate: DirectImageUpload) {
        if (candidate !== image) throw IOException("This photo approval belongs to a different selected area.")
        if (closed.get() || revoked.get() || !owner.isActive || snapshot() != initial)
            throw CancellationException("Photo sharing approval expired. Send the selected area again.")
    }
    internal fun claim(candidate: DirectImageUpload): BraveWebsiteCaptureConsent {
        requireCurrent(candidate)
        if (!claimed.compareAndSet(false, true)) throw IOException("This selected area was already used by another website request.")
        requireCurrent(candidate)
        return this
    }
    companion object Key : CoroutineContext.Key<BraveWebsiteCaptureConsent> {
        suspend fun <T> afterResolved(context: Context, image: DirectImageUpload, resolved: OnlineMediaMode,
            block: suspend () -> T): T {
            if (resolved != OnlineMediaMode.ERASE_METADATA || GhostOnlinePolicy.active() || image.engineName != AskBraveBrowser.NAME)
                throw IOException("This selected area has not been authorized for an Brave AI image upload.")
            currentCoroutineContext().ensureActive()
            val consent = BraveWebsiteCaptureConsent(context, image, requireNotNull(currentCoroutineContext()[Job]))
            val prefs = context.getSharedPreferences("circle_custom", 0)
            prefs.registerOnSharedPreferenceChangeListener(consent.listener)
            try {
                consent.requireCurrent(image)
                return withContext(consent) { block() }
            } finally {
                consent.closed.set(true)
                prefs.unregisterOnSharedPreferenceChangeListener(consent.listener)
            }
        }
    }
}
