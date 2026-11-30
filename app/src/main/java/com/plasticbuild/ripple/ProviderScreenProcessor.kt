package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import com.plasticbuild.ripple.ui.components.TextNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Provider assistance can edit recognized strings only; the existing parser owns every box and ID. */
internal object ProviderScreenProcessor {
    suspend fun process(context: Context, providerId: String, nodes: List<TextNode>, image: Bitmap,
        source: String, target: String, copy: Boolean, translate: Boolean, localOnly: Boolean, sessionOptIn: Boolean = false,
        mediaRequest: OnlineMediaRequest? = null): OnlineScreenResult {
        if (providerId == "ask_brave") {
            if (localOnly) throw IOException("Brave is online. Choose Local or Local AI to keep text on this device.")
            ScreenOnlinePolicy.requireAllowed(context, providerId, copy, translate)
            val record = resolveBrave(context)
            val copyAllowed = copy && (sessionOptIn || ProviderPolicy.copyTextEnabled(context, providerId))
            val translateAllowed = translate && (sessionOptIn || ProviderPolicy.translateEnabled(context, providerId))
            if (!copyAllowed && !translateAllowed) throw IOException("Brave text assistance is disabled. Local results remain available.")
            val answer = BraveWebsiteRequests.request(BraveScreenText.screen(nodes, source, target, copyAllowed, translateAllowed),
                emptyList(), BraveWebsitePurpose.SCREEN_TEXT) {
                if (ProviderRegistry.records.value.none { it == record }) throw kotlinx.coroutines.CancellationException("Brave availability changed")
            }.text
            ScreenOnlinePolicy.requireAllowed(context, providerId, copyAllowed, translateAllowed)
            return withContext(Dispatchers.Default) { BraveScreenText.screenAnswer(answer, nodes, image, source, target, copyAllowed, translateAllowed) }
        }
        if (!localOnly && (mediaRequest ?: OnlineMediaRequest(context)).resolvePhotos() != OnlineMediaMode.ERASE_METADATA)
            throw IOException("Local description keeps this screen on your device. Use the local OCR or translation results.")
        if (!localOnly) ScreenOnlinePolicy.requireAllowed(context, providerId, copy, translate)
        val record = resolve(context, providerId, localOnly)
        val copyAllowed = copy && (sessionOptIn || ProviderPolicy.copyTextEnabled(context, providerId))
        val translateAllowed = translate && (sessionOptIn || ProviderPolicy.translateEnabled(context, providerId))
        if (!copyAllowed && !translateAllowed) throw IOException("Screen assistance is disabled for this provider. Local results remain available.")
        if (record.id == "local") return LocalScreenProcessor.process(context, nodes, image, source, target, copyAllowed, translateAllowed)
        if (record.kind == ProviderKind.LOCAL) return LocalScreenProcessor.process(context, nodes, image, source, target, copyAllowed, translateAllowed,
            infer = { history, system -> local(context, record, history, system) }, promptProvider = record.provider)
        val attachment = withContext(Dispatchers.IO) { LumoAttachments.fromBitmap(image) }
        try {
            val payload = OnlineScreenProtocol.payload(nodes, attachment.images.single().jpeg, source, target, copyAllowed, translateAllowed,
                AssistantPromptSettings.screen(context, record.provider, copyAllowed, translateAllowed)).getJSONArray("messages")
            val system = payload.getJSONObject(0).getString("content")
            val reference = payload.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text")
            val result = PrivacyProcessing.guard(context) {
                ScreenOnlinePolicy.requireAllowed(context, providerId, copyAllowed, translateAllowed)
                OnlineProviderTransport.complete(record, ProviderRegistry.credential(context, record.id), listOf(LumoMessage("user", reference, listOf(attachment))), system) { }
            }
            return withContext(Dispatchers.Default) { OnlineScreenProtocol.parse(result, nodes, image, source, target, copyAllowed, translateAllowed) }
        } finally { attachment.discard() }
    }
    suspend fun selection(context: Context, providerId: String, text: String, localOnly: Boolean, sessionOptIn: Boolean = false): String {
        if (!localOnly && PrivacyProcessingSettings.enabled(context)) throw IOException("Local description keeps screen processing on this device.")
        if (!localOnly) ScreenOnlinePolicy.requireAllowed(context, providerId, translate = true, selection = text)
        if (text.length > if (localOnly) 1600 else 16000) throw IOException("Select a shorter passage or use Local translation.")
        if (providerId == "ask_brave") {
            if (localOnly) throw IOException("Brave is online. Choose Local translation to keep text on this device.")
            val record = resolveBrave(context)
            if (!sessionOptIn && !ProviderPolicy.translateEnabled(context, providerId)) throw IOException("Brave translation assistance is disabled.")
            val answer = BraveWebsiteRequests.request(BraveScreenText.selection(text), emptyList(), BraveWebsitePurpose.SCREEN_TEXT) {
                if (ProviderRegistry.records.value.none { it == record }) throw kotlinx.coroutines.CancellationException("Brave availability changed")
            }.text
            ScreenOnlinePolicy.requireAllowed(context, providerId, translate = true, selection = text)
            return BraveScreenText.selectionAnswer(answer)
        }
        val record = resolve(context, providerId, localOnly)
        if (!sessionOptIn && !ProviderPolicy.translateEnabled(context, providerId)) throw IOException("Translation assistance is disabled for this provider.")
        if (record.id == "local") return LocalScreenProcessor.translateSelection(context, text)
        val payload = OnlineScreenProtocol.textPayload(text,
            AssistantPromptSettings.screen(context, record.provider, copy = false, translate = true)).getJSONArray("messages")
        val system = payload.getJSONObject(0).getString("content")
        val history = listOf(LumoMessage("user", payload.getJSONObject(1).getString("content")))
        val answer = if (record.kind == ProviderKind.LOCAL) local(context, record, history, system)
            else PrivacyProcessing.guard(context) {
                if (PrivacyProcessingSettings.enabled(context)) throw IOException("Local description keeps selected text processing on this device.")
                ScreenOnlinePolicy.requireAllowed(context, providerId, translate = true, selection = text)
                OnlineProviderTransport.complete(record, ProviderRegistry.credential(context, record.id), history, system) { }
            }
        return OnlineScreenProtocol.textAnswer(answer)
    }
    private suspend fun resolveBrave(context: Context): ProviderRecord {
        val record = ProviderRegistry.resolve(context, "ask_brave")
            ?: throw IOException("Brave AI is unavailable.")
        if (!record.enabled || record.kind != ProviderKind.BRAVE_WEBSITE) throw IOException("Brave AI is disabled.")
        return record
    }
    private suspend fun resolve(context: Context, id: String, localOnly: Boolean): ProviderRecord {
        val record = ProviderRegistry.resolve(context, id) ?: throw IOException("This screen assistant was removed. Choose a replacement in Settings.")
        if (!record.enabled || !record.vision || (record.kind == ProviderKind.LOCAL) != localOnly)
            throw IOException("This connection cannot process this screen. Use Local processing or choose a compatible assistant.")
        return record
    }
    private suspend fun local(context: Context, record: ProviderRecord, history: List<LumoMessage>, system: String): String {
        val files = ImportedLocalModels.files(context, record.localModelId)
        if (files == null) throw IOException("This assistant's local model is unavailable. Nothing was sent online.")
        val messages = LocalChatInput.messages(history, system)
        LocalVisionRuntime.initialize(context)
        return ChatHistoryOptimizer.foregroundRequest {
            LocalVisionRuntime.generate(files.modelPath, files.projectorPath, system, messages, maxOutputTokens = 768) { }
        }
    }
}
