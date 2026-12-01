package com.plasticbuild.ripple

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.*
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One exact latest-turn photo; owns its temporary upload file, never the chat preview bitmap. */
internal class GoogleWebsitePhotoUpload(val attachment: LumoAttachment, val upload: DirectImageUpload,
    val recheck: () -> Unit) : AbstractCoroutineContextElement(Key), AutoCloseable {
    /** Ephemeral receipt of this exact one-use chooser; never a retained WebView or persisted photo. */
    private var suppliedOwner: Any? = null
    private var readyChip: String? = null
    private var closed = false
    internal data class Review(val owner: Any, val url: String, val probe: GoogleWebsitePhotoActions.Probe)
    internal fun suppliedTo(owner: Any): Boolean = !closed && suppliedOwner === owner
    internal fun supplied(owner: Any) {
        check(!closed && suppliedOwner == null) { "Google's one-use photo chooser was already supplied." }
        suppliedOwner = owner
    }
    internal fun composerReady(owner: Any, probe: GoogleWebsitePhotoActions.Probe) {
        check(suppliedTo(owner) && probe.state == "READY")
        readyChip = probe.chip
    }
    internal fun review(owner: Any, url: String, probe: GoogleWebsitePhotoActions.Probe): Review? {
        if (closed || !GoogleAiPage.googlePage(url) || !probe.document.isFinite() || probe.document <= 0) return null
        recheck()
        if (suppliedOwner == null) {
            if (probe.state !in setOf("ATTACH", "IMAGE") || !upload.canOffer(url, "Google")) return null
        } else {
            // A verification redirect may replace the document. The same view/one-use chooser,
            // exact unique filename and stable READY chip must still reconcile, and the broker
            // separately requires positive proof that Send never started. No upload is repeated.
            if (suppliedOwner !== owner || probe.state != "READY" ||
                !Regex("^[1-9][0-9]{0,7}x[1-9][0-9]{0,7}$").matches(probe.chip) ||
                readyChip?.let { it != probe.chip } == true) return null
        }
        return Review(owner, url, probe)
    }
    internal fun ownsReview(value: Review): Boolean = review(value.owner, value.url, value.probe) != null

    companion object Key : CoroutineContext.Key<GoogleWebsitePhotoUpload> {
        suspend fun prepare(context: Context, attachment: LumoAttachment, recheck: () -> Unit): GoogleWebsitePhotoUpload {
            var owned: DirectImageUpload? = null
            var delivered = false
            try { return withContext(Dispatchers.IO) {
            require(GoogleWebsiteContract.isSinglePhoto(attachment))
            ensureActive(); recheck()
            // Decode the immutable sanitized payload, not a borrowed/recyclable UI preview.
            val jpeg = PhotoUploadPrivacy.outgoingJpeg(attachment.images.single())
            val bytes = Base64.decode(jpeg, Base64.DEFAULT)
            val bitmap = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IOException("This photo could not be prepared for Google. It remains in Ripple.")
            } finally { bytes.fill(0) }
            try {
                ensureActive(); recheck()
                val prepared = DirectImageUpload.prepare(context, bitmap, "Google", 0)
                owned = prepared
                ensureActive(); recheck()
                GoogleWebsitePhotoUpload(attachment, prepared, recheck)
            } finally { bitmap.recycle() }
            }.also { delivered = true }
            } finally { if (!delivered) owned?.close() }
        }
    }
    override fun close() { closed = true; suppliedOwner = null; readyChip = null; upload.close() }
}
