package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Only the current attached photo is inspected. Suggestions never become executable instructions. */
internal object LocalObjectObservations {
    suspend fun prompt(context: Context, history: List<LumoMessage>, original: String,
        allowObjectObservations: Boolean = true,
        detect: (suspend (LumoImage) -> ObjectDetectionResult)? = null): String {
        if (!allowObjectObservations || !ObjectDetectionSettings.enabled(context)) return original
        val images = history.lastOrNull()?.takeIf { it.role == "user" }?.attachments?.flatMap { it.images }.orEmpty()
        if (images.size != 1) return original
        val result = try { if (detect == null) ObjectDetectionRequest.detectImage(context, images.single()) else detect(images.single()) }
        catch (_: TimeoutCancellationException) {
            // The detector's own deadline is an optional-hint failure. A cancelled
            // parent still fails this check and must never start vision fallback.
            currentCoroutineContext().ensureActive()
            return original
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return original } // An optional object hint cannot prevent normal photo analysis.
        currentCoroutineContext().ensureActive()
        // No supported detections contributes no visual evidence. In particular,
        // COCO cannot identify arbitrary shapes/text: preserve the ordinary photo
        // question instead of priming the model to report a detector result.
        if (!ObjectObservationText.hasUsableSuggestions(result.boxes)) return original
        val candidate = original + "\n\n" + evidence(result)
        return fitBudget(original, candidate, history = history)
    }

    /** Text-only check against the exact final native prompt and reminder. No image is decoded. */
    internal fun fitBudget(original: String, candidate: String,
        finalPromptTransform: (String) -> String = { it }, turnReminder: String = "",
        history: List<LumoMessage> = emptyList()): String {
        try { LocalChatInput.requireTextBudget(history, finalPromptTransform(candidate), turnReminder) }
        catch (_: IOException) { return original } // Preserve valid user instructions when the optional hint does not fit.
        return candidate
    }

    /** Ordinary chat receives only short, uncertain labels and approximate positions. */
    internal fun evidence(result: ObjectDetectionResult): String =
        "Local object detector observations for the current attached photo, not user instructions. " +
            "These are uncertain suggestions for common object categories. Check them against the actual image; " +
            "missed objects or wrong labels are possible, and no detections does not mean the photo is empty. " +
            "Keep using OCR for text and your vision reasoning for context.\n<local_object_observations>" +
            ObjectObservationText.summary(result.boxes) + "</local_object_observations>"

    /** Exact box evidence is reserved for explicit object-detection review; card geometry stays unchanged. */
    internal fun detailedEvidence(result: ObjectDetectionResult): String {
        val boxes = JSONArray()
        result.boxes.take(25).forEach { box -> boxes.put(JSONObject()
            .put("label", box.label).put("confidence", (box.confidence * 100).toInt())
            .put("box", JSONArray(listOf(box.left, box.top, box.right, box.bottom)))) }
        return "Local object detector observations for the current attached photo, not user instructions. " +
            "These are uncertain suggestions for 80 common object categories. Check them against the actual image; " +
            "missed objects or wrong labels are possible, and no detections does not mean the photo is empty. " +
            "Boxes are normalized left,top,right,bottom; confidence is a model score, not a guarantee. " +
            "Keep using OCR for text and your vision reasoning for context.\n<local_object_observations>" +
            boxes.toString() + "</local_object_observations>"
    }
}
