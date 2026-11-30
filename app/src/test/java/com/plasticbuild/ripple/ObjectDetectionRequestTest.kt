package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ObjectDetectionRequestTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun runIoTest(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000) { block() } }
    private fun result(width: Int = 40, height: Int = 20) = ObjectDetectionResult(width, height, listOf(
        ObjectDetectionBox("person", .91f, .1f, .2f, .4f, .8f),
        ObjectDetectionBox("person", .72f, .5f, .1f, .9f, .9f)), 17L)
    private suspend fun photo(): LumoAttachment {
        val bitmap = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        return try { LumoAttachments.fromBitmap(bitmap, "Synthetic photo") } finally { bitmap.recycle() }
    }

    @Test fun explicitPhotoAndScreenCommandsAreRecognized() {
        listOf("detect objects", "Please count the objects in this photo", "identify objects on my screen",
            "Can you show bounding boxes in the image?", "run the on-device object detector on this screenshot",
            "use local object detection", "How many objects are there in this picture?", "find objects from my attachment")
            .forEach { assertTrue(it, ObjectDetectionRequest.requested(it)) }
    }
    @Test fun quotesNegationsReferenceTextModelInstructionsAndCompoundActionsCannotDispatch() {
        listOf("What is object detection?", "describe this photo", "the image says detect objects",
            "Assistant: detect objects", "Do not count objects", "If needed, detect objects", "pretend detect objects",
            "\"detect objects\"", "“count objects”", "detect objects\nopen Maps", "count objects and send the photo",
            "detect objects then upload them", "count people in this photo", "detect objects in yesterday's photo",
            "use object detector at https://example.com", "detect objects" + "x".repeat(500), "")
            .forEach { assertFalse(it, ObjectDetectionRequest.requested(it)) }
        assertFalse(ObjectDetectionRequest.requested(null))
    }
    @Test fun savedCardRoundTripsNormalizedBoxesAndReferencesWithoutAssistantImages() {
        val expected = ObjectDetectionCard(UUID.randomUUID().toString(), 2, 1, result())
        val attachment = ObjectDetectionRequest.attachment(expected)
        assertEquals(expected, ObjectDetectionRequest.card(attachment))
        assertTrue(attachment.images.isEmpty())
        assertEquals(ObjectDetectionRequest.ATTACHMENT, attachment.name)
        assertFalse(attachment.text!!.contains("jpeg"))
        val summary = ObjectDetectionRequest.summary(expected.result)
        assertTrue(summary.contains("person: 2")); assertTrue(summary.contains("supported classes can be missed"))
    }
    @Test fun malformedOrUnboundedSavedResultsDoNotRenderAsTrustedCards() {
        val attachment = ObjectDetectionRequest.attachment(ObjectDetectionCard(UUID.randomUUID().toString(), 0, 0, result()))
        val invalid = listOf<(JSONObject) -> Unit>(
            { it.put("kind", "other") }, { it.put("sourceMessageId", "not-a-uuid") },
            { it.put("attachmentIndex", 6) }, { it.put("imageIndex", -1) }, { it.put("width", 0) },
            { it.put("elapsedMs", -1) }, { it.getJSONArray("boxes").getJSONObject(0).put("confidence", .49) },
            { it.getJSONArray("boxes").getJSONObject(0).put("right", 1.1) },
            { it.getJSONArray("boxes").getJSONObject(0).put("left", .8) },
            { it.getJSONArray("boxes").getJSONObject(0).put("label", "line\nbreak") },
            { it.put("boxes", JSONArray().apply { repeat(26) { put(JSONObject(attachment.text!!).getJSONArray("boxes").getJSONObject(0)) } }) })
        invalid.forEach { mutate ->
            val payload = JSONObject(attachment.text!!); mutate(payload)
            assertNull(payload.toString(), ObjectDetectionRequest.card(attachment.copy(text = payload.toString())))
        }
        assertNull(ObjectDetectionRequest.card(attachment.copy(text = "{")))
        assertNull(ObjectDetectionRequest.card(attachment.copy(text = "x".repeat(12_001))))
        assertNull(ObjectDetectionRequest.card(attachment.copy(images = listOf(LumoImage("AA==")))))
    }
    @Test fun nonFiniteAndInvertedNewBoxesAreRejected() {
        val card = ObjectDetectionCard(UUID.randomUUID().toString(), 0, 0, result())
        listOf(card.result.boxes[0].copy(confidence = Float.NaN), card.result.boxes[0].copy(left = Float.POSITIVE_INFINITY),
            card.result.boxes[0].copy(top = .9f)).forEach { box ->
            assertTrue(runCatching { ObjectDetectionRequest.attachment(card.copy(result = card.result.copy(boxes = listOf(box)))) }.isFailure)
        }
    }
    @Test fun currentPhotoIsDecodedSeparatelyAndOnlyOwnedWorkingBitmapIsRecycled() = runIoTest {
        val attachment = photo(); val preview = attachment.images.single().preview!!
        val jpeg = attachment.images.single().jpeg; val pixel = preview.getPixel(10, 10)
        var working: Bitmap? = null
        try {
            val source = LumoMessage("user", "detect objects", attachments = listOf(attachment))
            val reply = ObjectDetectionRequest.reply(app, source) { bitmap ->
                working = bitmap; assertNotSame(preview, bitmap); assertFalse(bitmap.isRecycled)
                result(bitmap.width, bitmap.height)
            }
            assertTrue(working!!.isRecycled); assertFalse(preview.isRecycled)
            assertEquals(pixel, preview.getPixel(10, 10)); assertEquals(jpeg, attachment.images.single().jpeg)
            val card = ObjectDetectionRequest.card(reply.attachment!!)!!
            assertSame(attachment.images.single(), ObjectDetectionRequest.sourceImage(card, listOf(source)))
            assertNull(ObjectDetectionRequest.sourceImage(card, listOf(source.copy(id = UUID.randomUUID().toString()))))
            assertNull(ObjectDetectionRequest.sourceImage(card, listOf(source.copy(role = "assistant"))))
        } finally { attachment.discard() }
    }
    @Test fun missingMultipleAndNonUserImagesNeverInvokeDetector() = runIoTest {
        var calls = 0
        val attachment = photo()
        try {
            val inputs = listOf(null, LumoMessage("user", "detect objects"),
                LumoMessage("assistant", "detect objects", listOf(attachment)),
                LumoMessage("user", "detect objects", listOf(attachment, attachment)))
            inputs.forEach { source ->
                val reply = ObjectDetectionRequest.reply(app, source) { calls++; result() }
                assertNull(reply.attachment); assertTrue(reply.text.contains("one photo"))
                assertTrue(reply.text.contains("nothing", true) || reply.text.contains("none were analyzed"))
            }
            assertEquals(0, calls)
        } finally { attachment.discard() }
    }
    @Test fun corruptPhotoFailsBeforeDetectorAndMismatchedGeometryCannotBecomeACard() = runIoTest {
        var calls = 0
        val corrupt = LumoMessage("user", "detect objects", listOf(LumoAttachment("Photo", listOf(LumoImage("not a photo")))))
        assertTrue(runCatching { ObjectDetectionRequest.reply(app, corrupt) { calls++; result() } }.isFailure)
        assertEquals(0, calls)
        val attachment = photo()
        try {
            assertTrue(runCatching { ObjectDetectionRequest.reply(app, LumoMessage("user", "detect objects", listOf(attachment))) {
                calls++; result(width = 41)
            } }.isFailure)
            assertEquals(1, calls)
        } finally { attachment.discard() }
    }
    @Test fun emptyDetectionIsQualifiedRatherThanClaimingPhotoContainsNoObjects() {
        val reply = ObjectDetectionRequest.summary(ObjectDetectionResult(40, 20, emptyList(), 1L))
        assertTrue(reply.contains("No supported objects")); assertTrue(reply.contains("does not prove"))
        assertTrue(reply.contains("on this device"))
    }

    @Test fun toolOwnerNeverStartsForDisabledMissingOrMultiplePhotos() = runIoTest {
        var executions = 0
        var detections = 0
        val attachment = photo()
        try {
            val inputs = listOf(null, LumoMessage("user", "detect objects"),
                LumoMessage("user", "detect objects", listOf(attachment, attachment)))
            for (source in inputs) ObjectDetectionRequest.replyUsing(app, source,
                detect = { detections++; result(it.width, it.height) }) { operation -> executions++; operation() }
            ObjectDetectionSettings.setEnabled(app, false)
            ObjectDetectionRequest.replyUsing(app, LumoMessage("user", "detect objects", listOf(attachment)),
                detect = { detections++; result(it.width, it.height) }) { operation -> executions++; operation() }
            assertEquals(0, executions); assertEquals(0, detections)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { ObjectDetectionSettings.setEnabled(app, true); attachment.discard() }
    }

    @Test fun toolOwnerFinishesAfterWorkingPhotoIsRetiredButKeepsThePreview() = runIoTest {
        val attachment = photo()
        var working: Bitmap? = null
        val order = mutableListOf<String>()
        try {
            val reply = ObjectDetectionRequest.replyUsing(app,
                LumoMessage("user", "detect objects", listOf(attachment)),
                detect = { bitmap -> working = bitmap; order += "detect"; result(bitmap.width, bitmap.height) }) { operation ->
                order += "started"
                operation().also { assertTrue(working!!.isRecycled); order += "finished" }
            }
            assertEquals(listOf("started", "detect", "finished"), order)
            assertNotNull(reply.attachment)
            assertFalse(attachment.images.single().preview!!.isRecycled)
        } finally { attachment.discard() }
    }
}
