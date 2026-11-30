package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.plasticbuild.ripple.ui.components.TextNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** Optional model assistance; coordinates and word IDs always come from local OCR. */
internal object LocalScreenProcessor {
    internal const val MAX_PARAGRAPH_CHARACTERS = 480
    internal const val MAX_PARAGRAPH_WORDS = 32

    suspend fun process(
        context: Context, nodes: List<TextNode>, bitmap: Bitmap, source: String, target: String,
        copyEnabled: Boolean, translationEnabled: Boolean,
        promptProvider: ChatProvider = ChatProvider.LOCAL,
        resolve: (suspend (LocalModelTask) -> ResolvedLocalModel?)? = null,
        infer: (suspend (List<LumoMessage>, String) -> String)? = null,
    ): OnlineScreenResult = withContext(Dispatchers.Default) {
        require(copyEnabled || translationEnabled)
        validate(nodes)
        if (translationEnabled) return@withContext translateRecognizedText(context, nodes, bitmap, source, target, promptProvider, resolve, infer)
        // Image evidence is needed only for explicit OCR correction, never for
        // ordinary translation of already readable OCR. Bound this optional path.
        val correctionCount = nodes.count { it.fullText.any(Char::isLetter) }
        if (correctionCount > 4) throw IOException("Select a smaller area for Local AI text correction, or use Local processing.")
        if (correctionCount == 0) return@withContext OnlineScreenResult(nodes, OnlineScreenProtocol.originalRegions(nodes), emptyList(), source, target, attemptedRegions = 0)
        var rejection: LocalModelAdmissionRejection? = null
        // Every region request includes a real crop. Use the same responsive photo
        // routing and full photo-memory admission as an image attached in chat.
        val route = if (infer == null || resolve != null) {
            (if (resolve != null) resolve(LocalModelTask.VISION) else LocalModelManager.resolveForTask(context,
                LocalModelTask.VISION, onRejected = { rejection = it }, releaseIdleOnInsufficientMemory = true))
                ?: throw IOException((rejection?.message() ?: "No suitable installed Local AI model is available.") +
                    " Use Local processing or check model settings.")
        } else null
        val inference: suspend (List<LumoMessage>, String) -> String = infer ?: { history, system -> complete(context, history, system, requireNotNull(route)) }
        val corrected = ArrayList<TextNode>(nodes.size)
        val originals = ArrayList<ScreenTranslator.Region>(nodes.size)
        val translations = ArrayList<ScreenTranslator.Region>()
        var incomplete = 0
        for (node in nodes) {
            currentCoroutineContext().ensureActive()
            if (node.fullText.none(Char::isLetter)) {
                corrected.add(node); originals.addAll(OnlineScreenProtocol.originalRegions(listOf(node))); continue
            }
            // A tightly cropped image retains small letters that disappear when a
            // full unfolded screen is reduced to the model's 768-pixel image size.
            val bounds = Rect(node.bounds).apply { inset(-8, -8) }
            if (!bounds.intersect(0, 0, bitmap.width, bitmap.height))
                throw IOException("A text region is outside the captured screen. Use Local processing.")
            val crop = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width(), bounds.height())
            val attachment = try { LumoAttachments.fromBitmap(crop, "Visible text") }
                finally { if (crop !== bitmap) crop.recycle() }
            try {
                val payload = OnlineScreenProtocol.payload(listOf(node), attachment.images.single().jpeg,
                    source, target, copyEnabled, translationEnabled,
                    AssistantPromptSettings.screen(context, promptProvider, copyEnabled, translationEnabled))
                val messages = payload.getJSONArray("messages")
                val instructions = messages.getJSONObject(0).getString("content")
                AssistantPromptSettings.requireLocalBudget(instructions)
                val reference = messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text")
                val answer = inference(listOf(LumoMessage("user", reference, listOf(attachment))), instructions)
                currentCoroutineContext().ensureActive()
                val result = try { OnlineScreenProtocol.parse(answer, listOf(node), bitmap, source, target, copyEnabled, translationEnabled) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                if (result == null || result.incompleteRegions != 0) {
                    // One unreadable status-bar/noise region must not discard valid
                    // neighboring labels. Keep its original text/geometry and label the result partial.
                    incomplete++
                    corrected.add(node)
                    originals.addAll(OnlineScreenProtocol.originalRegions(listOf(node)))
                } else {
                    corrected.addAll(result.nodes)
                    originals.addAll(result.originals)
                    translations.addAll(result.translations)
                }
            } finally { attachment.discard() }
        }
        if (incomplete == correctionCount) throw IOException("Local AI returned no usable screen text. Original text was kept. Try Local processing.")
        OnlineScreenResult(corrected, originals, translations, source, target, incomplete, correctionCount)
    }

    private suspend fun translateRecognizedText(
        context: Context, nodes: List<TextNode>, bitmap: Bitmap, source: String, target: String, provider: ChatProvider,
        resolve: (suspend (LocalModelTask) -> ResolvedLocalModel?)?, infer: (suspend (List<LumoMessage>, String) -> String)?,
    ): OnlineScreenResult {
        nodes.forEach { node ->
            if (node.bounds.isEmpty || node.bounds.left < 0 || node.bounds.top < 0 || node.bounds.right > bitmap.width || node.bounds.bottom > bitmap.height)
                throw IOException("A text region is outside this captured screen. Use Local processing.")
        }
        val plan = LocalScreenTextProtocol.plan(nodes, source, target, TranslationFitDiagnostics.enabled(context))
        if (plan.groups.isEmpty()) return OnlineScreenResult(nodes, plan.originals, emptyList(), source, target, attemptedRegions = 0)
        val instructions = LocalScreenTextProtocol.instructions(AssistantPromptSettings.screen(context, provider, copy = false, translate = true), plan)
        AssistantPromptSettings.requireLocalBudget(instructions + "\n" + plan.reference)
        var rejection: LocalModelAdmissionRejection? = null
        val route = if (infer == null || resolve != null) {
            (if (resolve != null) resolve(LocalModelTask.TRANSLATE) else LocalModelManager.resolveForTask(context,
                LocalModelTask.TRANSLATE, preferSmallForText = true, onRejected = { rejection = it }))
                ?: throw IOException((rejection?.message() ?: "No suitable installed Local AI translation model is available.") + " Use Local processing.")
        } else null
        val history = listOf(LumoMessage("user", "Translate these owned OCR paragraph IDs.\n<screen-reference>\n${plan.reference}\n</screen-reference>"))
        currentCoroutineContext().ensureActive()
        val answer = if (infer != null) infer(history, instructions) else
            complete(context, history, instructions, requireNotNull(route), LocalScreenTextProtocol.OUTPUT_TOKENS)
        currentCoroutineContext().ensureActive()
        return try { LocalScreenTextProtocol.result(answer, plan, bitmap, source, target) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: LocalScreenTextProtocol.ParseFailure) {
            if (TranslationFitDiagnostics.enabled(context) && !GhostOnlinePolicy.active()) throw IOException(failure.debugMessage(
                if (infer == null) LocalScreenTextProtocol.OUTPUT_TOKENS else null, route?.profile?.id))
            throw failure
        }
        catch (failure: Exception) { throw IOException("Local AI returned an incomplete translation. Original text was kept; use Local processing or Retry.", failure) }
    }

    internal fun validate(nodes: List<TextNode>) {
        if (nodes.size > 40 || nodes.any { it.fullText.length > MAX_PARAGRAPH_CHARACTERS || it.words.size > MAX_PARAGRAPH_WORDS })
            throw IOException("This screen has passages too long for the on-device model. Use Local processing for the full screen.")
    }

    suspend fun translateSelection(context: Context, text: String): String {
        if (text.length > 1600) throw IOException("Select a shorter passage for on-device AI, or use Local translation.")
        var rejection: LocalModelAdmissionRejection? = null
        val route = LocalModelManager.resolveForTask(context, LocalModelTask.TRANSLATE, onRejected = { rejection = it })
            ?: throw IOException((rejection?.message() ?: "No suitable installed Local AI model is available.") +
                " Use Local translation or check model settings.")
        val payload = OnlineScreenProtocol.textPayload(text,
            AssistantPromptSettings.screen(context, ChatProvider.LOCAL, copy = false, translate = true)).getJSONArray("messages")
        val answer = complete(context, listOf(LumoMessage("user", payload.getJSONObject(1).getString("content"))),
            payload.getJSONObject(0).getString("content"), route)
        return try { OnlineScreenProtocol.textAnswer(answer) }
        catch (failure: Exception) { throw IOException("Local AI returned an incomplete translation. Use Local translation.", failure) }
    }

    private suspend fun complete(context: Context, history: List<LumoMessage>, system: String, route: ResolvedLocalModel, outputTokens: Int = 768): String {
        val files = route.files
        LocalVisionRuntime.initialize(context)
        val messages = LocalChatInput.messages(history, system)
        return ChatHistoryOptimizer.foregroundRequest {
            currentCoroutineContext().ensureActive()
            LocalModelManager.recordUse(route)
            LocalVisionRuntime.generate(files.modelPath, files.projectorPath, system, messages, maxOutputTokens = outputTokens, modelTask = route.task,
                samplingPurpose = LocalInferenceSamplingPurpose.SCREEN_UTILITY) { }
        }
    }
}
