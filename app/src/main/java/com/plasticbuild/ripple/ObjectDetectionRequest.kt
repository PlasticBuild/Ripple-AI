package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class ObjectDetectionCard(val sourceMessageId: String, val attachmentIndex: Int,
    val imageIndex: Int, val result: ObjectDetectionResult)
internal data class ObjectDetectionReply(val text: String, val attachment: LumoAttachment? = null, val reviewed: Boolean = false)

/** Explicit current-turn image tools only. OCR, model responses and old photos cannot dispatch it. */
internal object ObjectDetectionRequest {
    const val TOOL = "Object detector"
    const val ATTACHMENT = "Object detection"
    const val KIND = "ripple_object_detection_v1"
    private val polite = Regex("^(?:please|can you|could you|would you|help me(?: to)?)\\s+", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("\\b(?:don't|do not|never|pretend|example|if|unless|when)\\b|[\\r\\n`;]|\\bthen\\b|\\band\\s+(?:send|upload|open|launch|delete)\\b", RegexOption.IGNORE_CASE)
    private val image = "(?:(?:this|the|my|these|an?) )?(?:photos?|pictures?|images?|screenshots?|screens?|attachments?|attached photo)"
    private val command = Regex("^(?:(?:detect|count|identify|find|show) (?:the )?(?:objects?|object boxes|bounding boxes)(?: (?:in|on|from) $image)?|(?:run|use) (?:the )?(?:local |on[ -]device )?object (?:detector|detection)(?: (?:on|for|in) $image)?|how many objects (?:are (?:there )?)?(?:in|on) $image)$", RegexOption.IGNORE_CASE)

    fun requested(input: String?): Boolean {
        if (input == null || input.length !in 1..500 || input.any(Char::isISOControl) || unsafe.containsMatchIn(input) ||
            input.trimStart().firstOrNull() in listOf('"', '“', '‘')) return false
        return command.matches(polite.replaceFirst(input.trim().trimEnd('.', '!', '?'), "").replace(Regex("\\s+"), " "))
    }

    suspend fun reply(context: Context, source: LumoMessage?, detect: suspend (Bitmap) -> ObjectDetectionResult): ObjectDetectionReply {
        return replyUsing(context, source, detect) { operation -> operation() }
    }

    /** The tool's lifecycle surrounds normal lazy decode as well as actual detector work. */
    internal suspend fun replyUsing(context: Context, source: LumoMessage?,
        detect: (suspend (Bitmap) -> ObjectDetectionResult)?,
        execute: suspend (suspend () -> ObjectDetectionResult) -> ObjectDetectionResult): ObjectDetectionReply {
        if (!ObjectDetectionSettings.enabled(context)) return ObjectDetectionReply("Object detection is off. Enable Object detector in Settings to detect objects on this device. Nothing was sent online.")
        val user = source?.takeIf { it.role == "user" } ?: return missingImage()
        val images = user.attachments.flatMapIndexed { attachmentIndex, attachment ->
            attachment.images.mapIndexed { imageIndex, image -> Triple(attachmentIndex, imageIndex, image) }
        }
        if (images.size != 1) return if (images.isEmpty()) missingImage() else ObjectDetectionReply(
            "Attach one photo or select one screen area for object detection. This turn contains ${images.size} images; none were analyzed or sent online.")
        val (attachmentIndex, imageIndex, image) = images.single()
        val result = execute { detectImage(context, image, detect) }
        return ObjectDetectionReply(summary(result), attachment(ObjectDetectionCard(user.id, attachmentIndex, imageIndex, result)))
    }
    private fun missingImage() = ObjectDetectionReply("Attach one photo or select a screen area, then ask ‘detect objects in this photo’. Only the image attached to that request is analyzed; nothing was sent online.")

    /** Shared bounded decode for app-owned photo evidence. Never recycles the visible preview. */
    suspend fun detectImage(context: Context, image: LumoImage,
        detect: (suspend (Bitmap) -> ObjectDetectionResult)? = null): ObjectDetectionResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!ObjectDetectionSettings.enabled(context)) throw IOException("Object detection is off. Nothing was sent online.")
        if (detect == null) {
            var width = 0
            var height = 0
            val result = LocalObjectDetector.detectOwned(context) {
                decode(image).also { width = it.width; height = it.height }
            }
            return@withContext checkedDimensions(context, width, height, result)
        }
        val bitmap = decode(image)
        try { checkedResult(context, bitmap, detect(bitmap)) } finally { bitmap.recycle() }
    }

    /** Validation occurs inside the lifecycle boundary before a tool can report success. */
    suspend fun checkedResult(context: Context, source: Bitmap, result: ObjectDetectionResult): ObjectDetectionResult {
        return checkedDimensions(context, source.width, source.height, result)
    }

    private suspend fun checkedDimensions(context: Context, width: Int, height: Int,
        result: ObjectDetectionResult): ObjectDetectionResult {
        currentCoroutineContext().ensureActive()
        if (!ObjectDetectionSettings.enabled(context)) throw IOException("Object detection was turned off. No result was retained.")
        requireValid(result)
        require(result.width == width && result.height == height) { "Object detection returned an invalid photo size." }
        return result
    }

    private fun decode(image: LumoImage): Bitmap {
        if (image.jpeg.length !in 1..4 * 1024 * 1024) throw IOException("This photo is too large for object detection. Attach a smaller photo.")
        val data = try { Base64.decode(image.jpeg, Base64.DEFAULT) } catch (_: IllegalArgumentException) { throw IOException("This photo could not be read. Attach it again.") }
        if (data.size !in 1..3 * 1024 * 1024) throw IOException("This photo could not be read. Attach a smaller photo.")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > 4_000_000L)
            throw IOException("This photo is too large or unreadable for object detection. Attach a smaller photo.")
        return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
            ?: throw IOException("This photo could not be decoded. Attach it again.")
    }

    fun summary(result: ObjectDetectionResult): String {
        requireValid(result)
        if (result.boxes.isEmpty()) return "No supported objects were detected above 50% confidence. This does not prove the photo contains no objects. Analysis stayed on this device."
        val counts = result.boxes.groupingBy { it.label }.eachCount().entries.joinToString(", ") { "${it.key}: ${it.value}" }
        return "Detected ${result.boxes.size} supported objects on this device: $counts. Boxes show detections above 50% confidence; objects outside the detector's supported classes can be missed."
    }

    private fun requireValid(result: ObjectDetectionResult) {
        require(result.width > 0 && result.height > 0 && result.width.toLong() * result.height <= 40_000_000L && result.elapsedMs in 0..60_000 && result.inferenceMs in 0..result.elapsedMs && result.boxes.size <= 25)
        result.boxes.forEach { box ->
            require(box.label.length in 1..80 && box.label == box.label.trim() && box.label.none(Char::isISOControl) &&
                box.confidence.isFinite() && box.confidence in .5f..1f &&
                listOf(box.left, box.top, box.right, box.bottom).all { it.isFinite() && it in 0f..1f } &&
                box.left < box.right && box.top < box.bottom)
        }
    }

    fun attachment(card: ObjectDetectionCard): LumoAttachment {
        requireValid(card.result)
        require(UUID.fromString(card.sourceMessageId).toString() == card.sourceMessageId && card.attachmentIndex in 0..5 && card.imageIndex in 0..5)
        val payload = JSONObject().put("kind", KIND).put("sourceMessageId", card.sourceMessageId)
            .put("attachmentIndex", card.attachmentIndex).put("imageIndex", card.imageIndex)
            .put("width", card.result.width).put("height", card.result.height).put("elapsedMs", card.result.elapsedMs).put("inferenceMs", card.result.inferenceMs)
            .put("boxes", JSONArray().apply { card.result.boxes.forEach { box -> put(JSONObject()
                .put("label", box.label).put("confidence", box.confidence.toDouble()).put("left", box.left.toDouble())
                .put("top", box.top.toDouble()).put("right", box.right.toDouble()).put("bottom", box.bottom.toDouble())) } })
        return LumoAttachment(ATTACHMENT, text = payload.toString())
    }

    fun card(attachment: LumoAttachment): ObjectDetectionCard? {
        if (attachment.name != ATTACHMENT || attachment.images.isNotEmpty() || attachment.text == null || attachment.text.length > 12_000) return null
        return runCatching {
            val payload = JSONObject(attachment.text)
            require(payload.getString("kind") == KIND)
            val boxes = payload.getJSONArray("boxes")
            require(boxes.length() <= 25)
            val result = ObjectDetectionResult(payload.getInt("width"), payload.getInt("height"),
                (0 until boxes.length()).map { index -> boxes.getJSONObject(index).let { box ->
                    ObjectDetectionBox(box.getString("label"), box.getDouble("confidence").toFloat(),
                        box.getDouble("left").toFloat(), box.getDouble("top").toFloat(), box.getDouble("right").toFloat(), box.getDouble("bottom").toFloat())
                } }, payload.getLong("elapsedMs"), payload.optLong("inferenceMs", 0))
            val card = ObjectDetectionCard(payload.getString("sourceMessageId"), payload.getInt("attachmentIndex"), payload.getInt("imageIndex"), result)
            attachment(card) // Same bounds and source-reference validation as new results.
            card
        }.getOrNull()
    }

    fun sourceImage(card: ObjectDetectionCard, history: List<LumoMessage>): LumoImage? = history
        .firstOrNull { it.id == card.sourceMessageId && it.role == "user" }?.attachments
        ?.getOrNull(card.attachmentIndex)?.images?.getOrNull(card.imageIndex)
}
