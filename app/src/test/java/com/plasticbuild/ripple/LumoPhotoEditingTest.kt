package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LumoPhotoEditingTest {
    private fun raster(format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG, width: Int = 12, height: Int = 8): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { bitmap.eraseColor(Color.CYAN); return ByteArrayOutputStream().use { bitmap.compress(format, 95, it); it.toByteArray() } }
        finally { bitmap.recycle() }
    }
    private fun attachment() = LumoAttachment("selected.jpg", listOf(LumoImage(Base64.encodeToString(raster(Bitmap.CompressFormat.JPEG), Base64.NO_WRAP))))
    private fun event(bytes: ByteArray = raster(), id: String = "image-1", encrypted: Boolean = false): String = JSONObject()
        .put("object", "lumo.image_data").put("image", JSONObject().put("id", id)
            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("encrypted", encrypted)).toString()
    private fun fails(block: () -> Unit) { assertTrue(runCatching(block).exceptionOrNull() is IOException) }

    @Test fun syntheticPrivacyFixtureHasRealJpegBoundsAndIsScrubbedBeforeEditing() {
        val bytes = PhotoPrivacyFixtures.bytes()
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        assertEquals("image/jpeg", options.outMimeType); assertEquals(3, options.outWidth); assertEquals(2, options.outHeight)
        assertEquals(PhotoPrivacyFixtures.JPEG, LumoPhotoEditing.preparedJpeg(PhotoPrivacyFixtures.JPEG))
        assertEquals(PhotoPrivacyFixtures.JPEG, LumoPhotoEditing.preparedJpeg(Base64.encodeToString(PhotoPrivacyFixtures.privateComment(), Base64.NO_WRAP)))
    }

    @Test fun explicitCurrentCommandsSelectGenerationOrExactlyOneEdit() {
        for (phrase in listOf("Create an image of a fox", "Could you generate a picture of a fox?", "Generate with Lumo: a fox")) {
            val run = LumoPhotoEditing.decide(phrase, emptyList()) as LumoPhotoEditing.Decision.Run
            assertEquals(LumoPhotoEditing.Operation.GENERATE, run.plan.operation)
        }
        for (phrase in listOf("Modify with Lumo: remove the background", "edit this image to remove the background", "modify this image remove the background", "transform this image into a watercolor", "make this photo look like a watercolor")) {
            val run = LumoPhotoEditing.decide(phrase, listOf(attachment())) as LumoPhotoEditing.Decision.Run
            assertEquals(LumoPhotoEditing.Operation.EDIT, run.plan.operation)
        }
        for (phrase in listOf("What does a fox look like?", "Explain how to create an image of a fox", "If I ask you to create an image of a fox", "\"Create an image of a fox\""))
            assertTrue(phrase, LumoPhotoEditing.decide(phrase, emptyList()) is LumoPhotoEditing.Decision.None)
        assertTrue(LumoPhotoEditing.decide("Create an image", emptyList()) is LumoPhotoEditing.Decision.Clarify)
        assertTrue(LumoPhotoEditing.decide("edit this image to remove a tree", emptyList()) is LumoPhotoEditing.Decision.Clarify)
        assertTrue(LumoPhotoEditing.decide("edit this image to remove a tree", listOf(attachment(), attachment())) is LumoPhotoEditing.Decision.Clarify)
        assertTrue(LumoPhotoEditing.decide("Generate with Lumo: " + "a".repeat(4100), emptyList()) is LumoPhotoEditing.Decision.Clarify)
        assertTrue(LumoPhotoEditing.decide("edit this image to " + "a".repeat(4100), listOf(attachment())) is LumoPhotoEditing.Decision.Clarify)
        assertTrue(LumoPhotoEditing.decide("Please explain this quote: Create an image of a fox", emptyList()) is LumoPhotoEditing.Decision.None)
        assertFalse((LumoPhotoEditing.decide("Create an image of a fox", emptyList()) as LumoPhotoEditing.Decision.Run).plan.forceLumo)
        assertTrue((LumoPhotoEditing.decide("Generate with Lumo: a fox", emptyList()) as LumoPhotoEditing.Decision.Run).plan.forceLumo)
        assertTrue((LumoPhotoEditing.decide("Use Lumo to create an image of a fox", emptyList()) as LumoPhotoEditing.Decision.Run).plan.forceLumo)
    }
    @Test fun directSemanticPhotoEditsAreExplicitAndExplanatorySentencesStayReferenceText() {
        val selected = listOf(attachment())
        for (command in listOf("remove the background from this photo", "add a red hat to this photo", "replace the sky in this photo with a sunset")) {
            val result = LumoPhotoEditing.decide(command, selected) as LumoPhotoEditing.Decision.Run
            assertEquals(LumoPhotoEditing.Operation.EDIT, result.plan.operation); assertEquals(command, result.plan.prompt)
            assertTrue(LumoPhotoEditing.decide(command, emptyList()) is LumoPhotoEditing.Decision.Clarify)
        }
        for (command in listOf("Edit this image is the command used in the tutorial", "Edit this image means change its pixels", "Edit this image adds a hat in the tutorial", "Edit this image to add a hat is just an example", "How do you remove the background from this photo?", "If I say remove the background from this photo", "Remove the metadata from this photo", "Add a file to this photo", "Add a red hat and upload a copy to this photo", "\"remove the background from this photo\""))
            assertTrue(command, LumoPhotoEditing.decide(command, selected) is LumoPhotoEditing.Decision.None)
        for (local in listOf("remove #ffffff background from this image", "rotate this image 90 degrees", "add a blurred frame to this image at 800x600"))
            assertTrue(local, LumoPhotoEditing.decide(local, selected) is LumoPhotoEditing.Decision.None)
        assertTrue(LumoPhotoEditing.decide("Modify with Lumo: make it look like an example from a tutorial", selected) is LumoPhotoEditing.Decision.Run)
    }
    @Test fun explicitImagePromptsPreserveHarmlessWhitespaceAndRejectOtherControls() {
        val instructions = "Make sky blue\nRemove the cloud\r\nKeep\tthe tree"
        val edited = LumoPhotoEditing.decide("Modify with Lumo: $instructions", listOf(attachment())) as LumoPhotoEditing.Decision.Run
        assertEquals(instructions, edited.plan.prompt); assertTrue(LumoPhotoEditing.valid(edited.plan))
        val payload = LumoPhotoEditing.payload(edited.plan, listOf(attachment()), "lumo-lite")
        val roundTrip = JSONObject(payload.toString()).getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertTrue(roundTrip.getJSONObject(0).getString("text").startsWith(instructions + "\n<lumo-image"))
        val generated = LumoPhotoEditing.decide("Generate with Lumo: A lake\nWith a blue boat", emptyList()) as LumoPhotoEditing.Decision.Run
        assertEquals("A lake\nWith a blue boat", generated.plan.prompt); assertTrue(LumoPhotoEditing.valid(generated.plan))
        assertTrue(LumoPhotoEditing.decide("remove the background\nfrom this photo", listOf(attachment())) is LumoPhotoEditing.Decision.None)
        for (control in listOf('\u0000', '\u0008', '\u000b', '\u001b', '\u007f')) {
            assertTrue(LumoPhotoEditing.decide("Modify with Lumo: Change${control}sky", listOf(attachment())) is LumoPhotoEditing.Decision.None)
            assertFalse(LumoPhotoEditing.valid(LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.EDIT, "Change${control}sky")))
        }
    }
    @Test fun payloadIsNativeToolOnlyAndSelectedSanitizedJpegSharesItsMarkerTurn() {
        val source = attachment().copy(text = "PRIVATE OLD HISTORY", document = LumoDocument.fromBytes("ORIGINAL SECRET".toByteArray(), "image/jpeg"))
        val request = LumoPhotoEditing.payload(LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.EDIT, "Make the sky blue"), listOf(source), "lumo-lite")
        assertEquals("edit_image", request.getJSONArray("tools").getJSONObject(0).getString("name"))
        assertEquals("auto", request.getString("tool_choice"))
        assertEquals(1, request.getJSONArray("messages").length())
        val message = request.getJSONArray("messages").getJSONObject(0)
        assertEquals("user", message.getString("role"))
        val parts = message.getJSONArray("content")
        assertEquals(2, parts.length())
        assertTrue(parts.getJSONObject(0).getString("text").contains("<lumo-image id=\""))
        assertTrue(parts.getJSONObject(0).getString("text").contains("source=\"user\""))
        assertTrue(parts.getJSONObject(1).getJSONObject("image_url").getString("url").startsWith("data:image/jpeg;base64,"))
        assertFalse(request.toString().contains("PRIVATE OLD HISTORY")); assertFalse(request.toString().contains("ORIGINAL SECRET"))
        assertFalse(request.has("request_key")); assertFalse(request.getJSONObject("lumo").has("request_key"))
        val generated = LumoPhotoEditing.payload(LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.GENERATE, "A fox", "16:9"), emptyList(), "lumo-max")
        assertEquals("generate_image", generated.getJSONArray("tools").getJSONObject(0).getString("name"))
        assertEquals("16:9", generated.getJSONObject("lumo").getString("image_aspect_ratio"))
        fails { LumoPhotoEditing.payload(LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.GENERATE, "A fox"), listOf(source), "lumo-lite") }
        fails { LumoPhotoEditing.payload(LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.GENERATE, "A fox", "5:4"), emptyList(), "lumo-lite") }
    }
    @Test fun completeNativeAndLegacyFinalImagesAreAcceptedAndDuplicateFramesAreDeduplicated() {
        val bytes = raster()
        val stream = LumoPhotoEditing.Stream()
        stream.consume(event(bytes)); stream.consume(event(bytes)); stream.consume("[DONE]")
        assertEquals(1, stream.finish().size); assertArrayEquals(bytes, stream.finish().single())
        stream.discard()
        val legacy = LumoPhotoEditing.Stream()
        legacy.consume(JSONObject().put("type", "image_data").put("image_id", "legacy").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("is_final", false).toString())
        legacy.consume(JSONObject().put("type", "image_data").put("image_id", "legacy").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("is_final", true).toString())
        legacy.consume("{\"type\":\"done\"}"); assertArrayEquals(bytes, legacy.finish().single()); legacy.discard()
        val optionalFinal = LumoPhotoEditing.Stream()
        optionalFinal.consume(JSONObject().put("type", "image_data").put("image_id", "legacy").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).toString())
        optionalFinal.consume("[DONE]"); assertArrayEquals(bytes, optionalFinal.finish().single()); optionalFinal.discard()
    }
    @Test fun missingTruncatedEncryptedMalformedAndConflictingResultsNeverBecomeImages() {
        fails { LumoPhotoEditing.Stream().apply { consume(event()) }.finish() }
        fails { LumoPhotoEditing.Stream().apply { consume("{\"choices\":[{\"delta\":{\"content\":\"![image](https://example.com/fake.png)\"}}]}"); consume("[DONE]") }.finish() }
        fails { LumoPhotoEditing.Stream().consume(event(encrypted = true)) }
        fails { LumoPhotoEditing.Stream().consume("{not json}") }
        fails { LumoPhotoEditing.Stream().consume("{\"error\":{\"message\":\"private backend error\"}}") }
        fails { LumoPhotoEditing.Stream().consume(event().replace("\"encrypted\":false", "\"encrypted\":\"false\"")) }
        val stream = LumoPhotoEditing.Stream()
        try { stream.consume(event()); fails { stream.consume(event(raster(width = 13))) } } finally { stream.discard() }
        val invalid = JSONObject(event()).apply { getJSONObject("image").put("data", "data:image/png;base64,AAAA") }
        fails { LumoPhotoEditing.Stream().consume(invalid.toString()) }
    }
    @Test fun outputRetainsRealPixelsAndPngExportWithOwnedPreview() = runBlocking {
        val bytes = raster()
        val result = LumoPhotoEditing.output(bytes, "native.png")
        try {
            assertEquals("image/png", result.document?.mime)
            assertEquals(12, result.images.single().preview!!.width)
            assertEquals(8, result.images.single().preview!!.height)
            assertNotEquals(0, result.images.single().preview!!.getPixel(2, 2))
            assertTrue(bytes.any { it.toInt() != 0 }) // Output helper does not take caller byte ownership.
            assertNotNull(LumoPhotoEditing.payload(LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.EDIT, "Make it green"), listOf(result), "lumo-lite"))
        } finally { result.discard() }
    }
    @Test fun outputRejectsIncompleteAnimatedOversizedDimensionsAndNonRasterBytes() = runBlocking {
        for (bytes in listOf("<svg>fake</svg>".toByteArray(), raster().dropLast(12).toByteArray(), raster(Bitmap.CompressFormat.JPEG).dropLast(2).toByteArray(), raster(width = 4097, height = 1), raster(width = 2049, height = 2049))) {
            assertTrue(runCatching { LumoPhotoEditing.output(bytes, "invalid.png") }.exceptionOrNull() is IOException)
        }
        // APNG animation-control chunk before IEND must never silently become a first-frame image.
        val png = raster(); val marker = byteArrayOf(0, 0, 0, 0, 97, 99, 84, 76, 0, 0, 0, 0)
        val apng = png.dropLast(12).toByteArray() + marker + png.takeLast(12).toByteArray()
        assertTrue(runCatching { LumoPhotoEditing.output(apng, "animated.png") }.exceptionOrNull() is IOException)
        fails { LumoPhotoEditing.preparedJpeg(Base64.encodeToString(raster(Bitmap.CompressFormat.JPEG, 1601, 1), Base64.NO_WRAP)) }
        fails { LumoPhotoEditing.preparedJpeg(Base64.encodeToString(raster(), Base64.NO_WRAP)) }
    }
    @Test fun localOnlyAndGhostEditsAreRejectedBeforeAnyTransport() = runBlocking {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        ChatRoutingSettings.setLocalOnly(context, true)
        try {
            assertTrue(runCatching { LumoPhotoEditing.execute(context, LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.GENERATE, "A fox"), emptyList()) }.exceptionOrNull() is IOException)
        } finally { ChatRoutingSettings.setLocalOnly(context, false) }
        GhostOnlinePolicy.run(true, { false }) {
            assertTrue(runCatching { LumoPhotoEditing.execute(context, LumoPhotoEditing.Plan(LumoPhotoEditing.Operation.EDIT, "A blue sky"), listOf(attachment())) }.exceptionOrNull() is IOException)
        }
    }
}
