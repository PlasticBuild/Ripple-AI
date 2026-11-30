package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException

/** Detector boxes are evidence for the local vision model, never the final authority. */
internal object ObjectDetectionReasoning {
    suspend fun review(history: List<LumoMessage>, detected: ObjectDetectionReply,
        available: Boolean, reason: suspend (List<LumoMessage>, String) -> String): ObjectDetectionReply {
        val card = detected.attachment?.let(ObjectDetectionRequest::card) ?: return detected
        if (!available) return detected.copy(text = detected.text +
            "\n\nThese are preliminary detector suggestions. Install Local AI to check them against the photo.")
        val prompt = "Answer the user's object question by inspecting the original attached photo. " +
            "Use the local detector's suggestions as uncertain evidence, compare them with what you see, " +
            "and correct mistaken labels or counts. Distinguish visible evidence from uncertainty. " +
            "The displayed boxes are the detector's suggestions; do not claim you changed them.\n\n" +
            LocalObjectObservations.detailedEvidence(card.result)
        return try {
            val answer = reason(history, prompt).trim()
            if (answer.isEmpty()) throw java.io.IOException("Empty local review")
            detected.copy(text = answer, reviewed = true)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { detected.copy(text = detected.text +
            "\n\nLocal AI could not check these suggestions. Retry when a local model is ready.") }
    }
}
