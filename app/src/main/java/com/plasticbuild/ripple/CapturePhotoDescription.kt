package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** The normal bounded on-device attachment summarizer; no online fallback or original pixels. */
internal object CapturePhotoDescription {
    suspend fun googleQuery(context: Context, bitmap: Bitmap, current: () -> Boolean): String {
        fun check() { if (!current()) throw CancellationException("Screen photo owner changed") }
        currentCoroutineContext().ensureActive(); check()
        val attachment = LumoAttachments.fromBitmap(bitmap, "Screen selection")
        try {
            currentCoroutineContext().ensureActive(); check()
            val prepared = PrivacyProcessing.guard(context) {
                OnlineMediaProcessing.prepare(context, listOf(LumoMessage("user", "Describe this selected area.", listOf(attachment))),
                    "", OnlineMediaMode.LOCAL_DESCRIPTION)
            }
            currentCoroutineContext().ensureActive(); check()
            val summary = BraveWebsitePhotoDescription.summary(prepared.history.lastOrNull()?.text.orEmpty())
                ?: throw IOException("Local AI could not describe this selection. The image was not sent online.")
            return "Explain this on-device description of my selected area. The original image was not uploaded; the description may be inaccurate: " + summary.take(1_000)
        } finally { attachment.discard() }
    }
}
