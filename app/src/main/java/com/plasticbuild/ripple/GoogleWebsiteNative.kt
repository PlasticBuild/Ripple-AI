package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

internal object GoogleWebsiteNative {
    const val PHOTO_ONLY_QUESTION = "What is in this photo?"
    suspend fun complete(context: Context, history: List<LumoMessage>, status: (String?) -> Unit,
        explicitSend: ChatRoutingSettings.ExplicitSend?, update: (String) -> Unit,
        onlineMediaMode: OnlineMediaMode? = null, authorizeOnlineMedia: (suspend () -> OnlineMediaMode?)? = null,
        finalAnswerStyle: String = ""): String {
        // The broker alone authenticates prior photos it emitted in this same live session.
        val exact = GoogleWebsiteContract.input(history, allowLatestPhoto = true, allowPhotoReferences = true)
        val photo = GoogleWebsiteContract.latestPhoto(exact)
        val recovery = currentCoroutineContext()[AssistantRecoveryTransportCheck]
        val record = ProviderRegistry.resolve(context, "google_ai") ?: throw IOException("Google AI is unavailable. Your chat is kept.")
        fun recheck() { recovery?.check(); ChatRoutingSettings.requireAllowed(context, record, explicitSend) }
        recheck(); currentCoroutineContext().ensureActive(); DeviceConnectivity.requireOnline(context, "Google AI website")
        status("Reading Google AI's website…")
        var reply: GoogleWebsiteReply? = null
        var transferred = false
        var photoUpload: GoogleWebsitePhotoUpload? = null
        try {
            if (photo != null) {
                if (currentCoroutineContext()[GoogleWebsiteRequests] == null)
                    throw IOException("Open this chat in Ripple to send its photo to Google. Your photo remains in Ripple.")
                if (GhostOnlinePolicy.active()) throw IOException("Original photos stay on this device in Ghost mode.")
                val media = OnlineMediaRequest(context, onlineMediaMode, authorizeOnlineMedia)
                if (media.resolvePhotos() != OnlineMediaMode.ERASE_METADATA)
                    throw IOException("Local description keeps this photo on your device. Choose metadata-free photo sharing or another provider; nothing was uploaded.")
                val policy = listOf(OnlineMediaSettings.mode(context), OnlineMediaSettings.askEveryTime(context))
                PrivacyProcessing.guard(context) { photoUpload = GoogleWebsitePhotoUpload.prepare(context, photo) {
                    recheck()
                    if (PrivacyProcessingSettings.enabled(context) || policy != listOf(OnlineMediaSettings.mode(context), OnlineMediaSettings.askEveryTime(context)))
                        throw IOException("Photo-sharing settings changed. Nothing more was sent to Google.")
                } }
            }
            val answer = withContext((photoUpload ?: kotlin.coroutines.EmptyCoroutineContext) +
                WebsiteFinalAnswerStyle(finalAnswerStyle)) {
                GoogleWebsiteRequests.request(exact, update, ::recheck)
            }.also { reply = it }
            currentCoroutineContext().ensureActive(); recheck()
            val output = currentCoroutineContext()[GoogleWebsiteReplyOutput]
            if (answer.attachments.isNotEmpty() && output == null) throw IOException("This chat cannot receive Google's photo results. Nothing was attached to another chat.")
            output?.accept?.invoke(answer)
            transferred = true
            update(answer.text)
            return answer.text
        } finally { photoUpload?.close(); status(null); if (!transferred) reply?.discard() }
    }
}
