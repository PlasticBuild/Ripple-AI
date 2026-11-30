package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.*
import java.io.IOException

internal object DuckAiWebsiteNative {
    const val PHOTO_ONLY_QUESTION = "What is in this photo?"
    suspend fun complete(context: Context, history: List<LumoMessage>, status: (String?) -> Unit,
        explicitSend: ChatRoutingSettings.ExplicitSend?, update: (String) -> Unit,
        onlineMediaMode: OnlineMediaMode? = null, authorizeOnlineMedia: (suspend () -> OnlineMediaMode?)? = null,
        mediaRequest: OnlineMediaRequest? = null, finalAnswerStyle: String = ""): String {
        val inputHistory = DuckAiWebsiteRequests.prepare(history, explicitSend)
        val latest = inputHistory.lastOrNull()?.takeIf { it.role == "user" } ?: throw IOException("Write the question you want to send to Duck.ai.")
        val model = DuckAiWebsiteContract.models.firstOrNull { it.id == DuckAiSettings.model(context) } ?: throw IOException("Choose an available Duck.ai model before sending.")
        val photo = DuckAiWebsiteInput.photo(latest)
        if (latest.attachments.isNotEmpty() && photo == null) throw IOException("Duck.ai accepts one photo per message on supported models. Files and extra photos remain in Ripple; nothing was uploaded.")
        if (photo != null && !model.imageControl) throw IOException("${model.title} has no photo upload control on Duck.ai. Choose a supported model; the photo remains in Ripple.")
        if (currentCoroutineContext()[DuckAiWebsiteRequests] == null) throw IOException("Open this chat in Ripple to use Duck.ai's website.")
        val record = ProviderRegistry.resolve(context, "duck_ai") ?: throw IOException("Duck.ai is unavailable. Your chat is kept.")
        val recovery = currentCoroutineContext()[AssistantRecoveryTransportCheck]
        var mediaFingerprint: List<Any?>? = null
        fun fingerprint(): List<Any?> = listOf(OnlineMediaSettings.mode(context), OnlineMediaSettings.askEveryTime(context),
            PrivacyProcessingSettings.enabled(context), AssistantHelpSettings.consentRevision(context))
        fun recheck() {
            recovery?.check(); ChatRoutingSettings.requireAllowed(context, record, explicitSend)
            if (DuckAiSettings.model(context) != model.id) throw CancellationException("Duck.ai model changed")
            if (mediaFingerprint?.let { it != fingerprint() } == true) throw CancellationException("Photo sharing settings changed")
        }
        recheck(); currentCoroutineContext().ensureActive(); DeviceConnectivity.requireOnline(context, "Duck.ai website")
        if (GhostOnlinePolicy.active()) throw IOException("Duck.ai's website is unavailable in Ghost chats. Nothing was sent.")
        var upload: DuckAiPhotoUpload? = null
        var reply: DuckAiWebsiteReply? = null
        var transferred = false
        status("Preparing Duck.ai website request…")
        try {
            if (photo != null) {
                val mode = (mediaRequest ?: OnlineMediaRequest(context, onlineMediaMode, authorizeOnlineMedia)).resolvePhotos()
                if (mode != OnlineMediaMode.ERASE_METADATA) throw IOException("Your photo stayed on this device. Choose photo upload to send it to Duck.ai, or use Local AI; no description was substituted.")
                currentCoroutineContext().ensureActive(); recheck(); mediaFingerprint = fingerprint()
                PrivacyProcessing.guard(context) { upload = DuckAiPhotoUpload.prepare(context, photo) }
            }
            val answer = withContext(WebsiteFinalAnswerStyle(finalAnswerStyle)) {
                DuckAiWebsiteRequests.request(inputHistory, update, ::recheck, upload)
            }.also { reply = it }
            currentCoroutineContext().ensureActive(); recheck()
            val output = currentCoroutineContext()[DuckAiWebsiteReplyOutput]
            if (answer.attachments.isNotEmpty() && output == null) throw IOException("This chat cannot receive Duck.ai's returned files.")
            output?.accept?.invoke(answer); transferred = true; update(answer.text)
            return answer.text
        } finally { status(null); upload?.close(); if (!transferred) reply?.discard() }
    }
}
