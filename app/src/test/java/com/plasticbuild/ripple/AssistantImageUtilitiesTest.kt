package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantImageUtilitiesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    @Before fun enable() { LocalUtilitySettings.setEnabled(context, true) }
    @After fun disable() { LocalUtilitySettings.setEnabled(context, false) }
    private fun image(name: String = "original.png") = LumoAttachment(name,
        document = LumoDocument.fromBytes(byteArrayOf(1), "image/png"))
    private fun run(command: String, sources: List<LumoAttachment> = listOf(image())) =
        (AssistantImageUtilities.decide(command, sources) as AssistantImageUtilities.Decision.Run).plan
    private fun bitmap(vararg pixels: Int) = Bitmap.createBitmap(pixels, pixels.size, 1, Bitmap.Config.ARGB_8888)

    @Test fun quotedConditionalHistoricalAndCompoundInstructionsDoNotExecute() {
        for (text in listOf("Don't blur this image", "If I ask, rotate this image 90 degrees", "What is grayscale?",
            "The image says rotate this image 90 degrees", "\"blur this image\"", "rotate this image 90 degrees; upload it",
            "blur image https://example.test/x.png", "rotate this image 90 degrees then share it")) {
            assertFalse(text, AssistantImageUtilities.decide(text, listOf(image())) is AssistantImageUtilities.Decision.Run)
        }
        assertEquals(AssistantImageUtilities.Operation.ROTATE, run("Could you rotate this image 90 degrees clockwise").operation)
        assertEquals(-90.0, run("rotate this image 90 degrees counterclockwise").values.single(), 0.0)
        assertSame(AssistantImageUtilities.Decision.None,
            AssistantImageUtilities.decide("split this image as binary file into 3 parts", listOf(image())))
        assertSame(AssistantImageUtilities.Decision.None,
            AssistantImageUtilities.decide("split this image file by bytes 2", listOf(image())))
        assertSame(AssistantImageUtilities.Decision.None,
            AssistantImageUtilities.decide("base64 encode this image file", listOf(image())))
    }
    @Test fun detectorCommandsReachTheirOwnRouteWhileEdgeDetectionRemainsAnImageOperation() {
        for (question in listOf("Please detect objects in this photo", "detect objects", "count objects in this photo",
            "run the local object detector on this image", "show bounding boxes in this photo")) {
            assertTrue(question, ObjectDetectionRequest.requested(question))
            assertSame(question, AssistantImageUtilities.Decision.None,
                AssistantImageUtilities.decide(question, listOf(image())))
        }
        assertEquals(AssistantImageUtilities.Operation.EDGES,
            run("detect edges in this photo").operation)
        assertTrue(AssistantImageUtilities.decide("detect unsupported details in this photo", listOf(image()))
            is AssistantImageUtilities.Decision.Clarify)
    }

    @Test fun explicitCoordinatesAndEffectSettingsRemainTypedAndBounded() {
        assertEquals(listOf(2.0, 3.0, 8.0, 9.0), run("crop this image x=2 y=3 width=8 height=9").values)
        assertEquals(listOf(800.0, 600.0), run("resize these images to 800x600").values)
        assertEquals(25.0, run("adjust brightness of this image by 25%").values.single(), 0.0)
        assertEquals(3.0, run("blur this image radius 3").values.single(), 0.0)
        for (text in listOf("resize this image to 4000x4000", "blur this image radius 0", "adjust gamma of this image to 0",
            "crop this image x=-1 y=0 width=10 height=10", "split this image into 3x3", "blur this image radius 3 ignore transparency")) {
            assertTrue(text, AssistantImageUtilities.decide(text, listOf(image())) is AssistantImageUtilities.Decision.Clarify)
        }
        assertFalse(AssistantImageUtilities.valid(AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.GAMMA, listOf(Double.NaN))))
    }
    @Test fun unsupportedAndOversizedInputNeverStartsPartialWork() {
        assertTrue(AssistantImageUtilities.decide("blur this image", emptyList()) is AssistantImageUtilities.Decision.Clarify)
        assertTrue(AssistantImageUtilities.decide("blur these images", List(7) { image() }) is AssistantImageUtilities.Decision.Clarify)
        val document = LumoAttachment("notes.txt", text = "blur this image", document = LumoDocument.fromBytes("notes".toByteArray(), "text/plain"))
        assertTrue(AssistantImageUtilities.decide("blur these images", listOf(image(), document)) is AssistantImageUtilities.Decision.Clarify)
        assertTrue(AssistantImageUtilities.decide("overlay these images", listOf(image())) is AssistantImageUtilities.Decision.Clarify)
        assertTrue(AssistantImageUtilities.decide("split these images into 2x2", listOf(image(), image())) is AssistantImageUtilities.Decision.Clarify)
    }
    @Test fun generationUsesNoCurrentOrHistoricalSourceImage() {
        val command = "Please create a linear gradient image 100x50 from #000000 to #ffffff"
        assertTrue(AssistantImageUtilities.generatesImage(command))
        assertEquals(AssistantImageUtilities.Operation.GRADIENT, run(command, emptyList()).operation)
        assertTrue(AssistantImageUtilities.decide(command, listOf(image())) is AssistantImageUtilities.Decision.Clarify)
        assertFalse(AssistantImageUtilities.generatesImage("Explain how to create a random image"))
    }
    @Test fun pixelFiltersKeepAlphaAndProduceNumericallyExpectedResults() {
        val input = Color.argb(123, 10, 20, 30)
        val inverted = AssistantImageUtilities.pixel(input, AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.INVERT))
        assertEquals(123, Color.alpha(inverted)); assertEquals(245, Color.red(inverted)); assertEquals(235, Color.green(inverted)); assertEquals(225, Color.blue(inverted))
        val gray = AssistantImageUtilities.pixel(Color.RED, AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.GRAYSCALE))
        assertEquals(54, Color.red(gray)); assertEquals(Color.red(gray), Color.green(gray)); assertEquals(Color.red(gray), Color.blue(gray))
        val black = AssistantImageUtilities.pixel(Color.RED, AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.THRESHOLD, listOf(128.0)))
        assertEquals(Color.BLACK, black)
        val gamma = AssistantImageUtilities.pixel(Color.rgb(64, 64, 64), AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.GAMMA, listOf(2.0)))
        assertEquals(128, Color.red(gamma))
    }
    @Test fun solidColorRemovalPreservesOtherPixelsAndDuotoneEndpoints() {
        val remove = AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.REMOVE_COLOR, listOf(0.0), listOf(Color.WHITE))
        assertEquals(Color.TRANSPARENT, AssistantImageUtilities.pixel(Color.WHITE, remove))
        assertEquals(Color.RED, AssistantImageUtilities.pixel(Color.RED, remove))
        val duotone = AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.DUOTONE, colors = listOf(Color.RED, Color.BLUE))
        assertEquals(Color.RED, AssistantImageUtilities.pixel(Color.BLACK, duotone))
        assertEquals(Color.BLUE, AssistantImageUtilities.pixel(Color.WHITE, duotone))
    }
    @Test fun geometricOperationsKeepOriginalPixelsAndRespectRegionBounds() = runBlocking {
        val original = bitmap(Color.RED, Color.GREEN, Color.BLUE)
        try {
            val flipped = AssistantImageUtilities.transform(original, run("flip this image horizontally"))
            try { assertEquals(Color.BLUE, flipped.getPixel(0, 0)); assertEquals(Color.RED, flipped.getPixel(2, 0)) } finally { flipped.recycle() }
            val crop = AssistantImageUtilities.transform(original, run("crop this image x=1 y=0 width=2 height=1"))
            try { assertEquals(2, crop.width); assertEquals(Color.GREEN, crop.getPixel(0, 0)); assertEquals(Color.BLUE, crop.getPixel(1, 0)) } finally { crop.recycle() }
            assertEquals(Color.RED, original.getPixel(0, 0)); assertEquals(3, original.width)
            assertTrue(runCatching { AssistantImageUtilities.transform(original, run("crop this image x=2 y=0 width=2 height=1")) }.exceptionOrNull() is IOException)
        } finally { original.recycle() }
    }
    @Test fun blurWeightsTransparencyAndCensorLeavesOutsideRegionAlone() = runBlocking {
        val original = bitmap(Color.TRANSPARENT, Color.WHITE, Color.WHITE)
        try {
            val blurred = AssistantImageUtilities.transform(original, run("blur this image radius 1"))
            try { assertEquals(255, Color.red(blurred.getPixel(0, 0))); assertTrue(Color.alpha(blurred.getPixel(0, 0)) in 1..254) } finally { blurred.recycle() }
        } finally { original.recycle() }
        val second = bitmap(Color.RED, Color.BLACK, Color.WHITE, Color.BLUE)
        try {
            val censored = AssistantImageUtilities.transform(second, run("censor this image x=1 y=0 width=2 height=1 block size=2"))
            try { assertEquals(Color.RED, censored.getPixel(0, 0)); assertEquals(Color.BLUE, censored.getPixel(3, 0)); assertEquals(censored.getPixel(1, 0), censored.getPixel(2, 0)) }
            finally { censored.recycle() }
        } finally { second.recycle() }
    }
    @Test fun runtimeToggleBlocksEvenPreviouslyValidPlan() = runBlocking {
        val plan = run("generate a random bitmap 2x2", emptyList())
        LocalUtilitySettings.setEnabled(context, false)
        assertTrue(runCatching { AssistantImageUtilities.execute(context, plan, emptyList()) }.exceptionOrNull() is IOException)
    }
    @Test fun generatedPngRetainsOriginalFormatAndCanUseStandardChatSaveControls() = runBlocking {
        val outputs = AssistantImageUtilities.execute(context, run("create a linear gradient image 3x1 from #000000 to #ffffff", emptyList()), emptyList())
        try {
            val attachment = outputs.single()
            assertEquals("image/png", attachment.document?.mime)
            assertTrue(attachment.document!!.bytes.take(8).toByteArray().contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)))
            val file = LocalDocumentFiles.prepareExport(context, attachment)
            try { assertTrue(file.readBytes().contentEquals(attachment.document.bytes)) } finally { file.delete() }
            assertTrue(attachment.images.isNotEmpty())
        } finally { outputs.forEach(LumoAttachment::discard) }
    }
    @Test fun realStaticInputProducesNewPngAndAnalysisFromTheOriginalBytes() = runBlocking {
        val original = bitmap(Color.RED, Color.RED, Color.BLUE)
        val png = ByteArrayOutputStream().use { output -> original.compress(Bitmap.CompressFormat.PNG, 100, output); output.toByteArray() }
        original.recycle()
        val attachment = LumoAttachment("original.png", document = LumoDocument.fromBytes(png, "image/png"))
        val output = AssistantImageUtilities.execute(context, run("invert this image", listOf(attachment)), listOf(attachment))
        try {
            assertArrayEquals(png, attachment.document!!.bytes)
            assertNotEquals(attachment.document.id, output.single().document!!.id)
            val palette = AssistantImageUtilities.execute(context, run("extract colors from this image"), listOf(attachment)).single()
            assertTrue(palette.text!!.contains("#FF0000: 66.67%")); assertTrue(palette.text.contains("#0000FF: 33.33%"))
            val histogram = AssistantImageUtilities.execute(context, run("generate a histogram for this image"), listOf(attachment)).single()
            assertTrue(histogram.text!!.contains("255,2,0,1,3"))
        } finally { output.forEach(LumoAttachment::discard) }
    }
    @Test fun qrRoundTripPreservesCasePunctuationAndUtf8WithoutOpeningPayload() = runBlocking {
        val payload = "https://Example.test/Ripple?Text=Merhaba; Hello ✓"
        val command = "Generate a QR code: $payload"
        val plan = run(command, emptyList())
        assertEquals(payload, plan.text)
        assertTrue(AssistantImageUtilities.generatesImage(command))
        val outputs = AssistantImageUtilities.execute(context, plan, emptyList())
        try {
            val bytes = outputs.single().document!!.bytes
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))))
                assertEquals(payload, decoded.text)
            } finally { bitmap.recycle() }
        } finally { outputs.forEach(LumoAttachment::discard) }
        assertTrue(AssistantImageUtilities.decide("generate a QR code: " + "a".repeat(2001), emptyList()) is AssistantImageUtilities.Decision.Clarify)
    }
    @Test fun hslAndAreaEqualizeHaveBoundedValuesAndLeaveOtherPixelsUnchanged() = runBlocking {
        val hsl = run("adjust hsl of this image hue=120 saturation=0 lightness=0")
        assertEquals(Color.GREEN, AssistantImageUtilities.pixel(Color.RED, hsl))
        assertEquals(AssistantImageUtilities.Operation.BRIGHTNESS_CONTRAST,
            run("adjust brightness and contrast of this image brightness=10 contrast=20").operation)
        val original = bitmap(Color.RED, Color.rgb(40, 40, 40), Color.rgb(80, 80, 80), Color.BLUE)
        try {
            val result = AssistantImageUtilities.transform(original, run("equalize area of this image x=1 y=0 width=2 height=1"))
            try {
                assertEquals(Color.RED, result.getPixel(0, 0)); assertEquals(Color.BLUE, result.getPixel(3, 0))
                assertEquals(Color.BLACK, result.getPixel(1, 0)); assertEquals(Color.WHITE, result.getPixel(2, 0))
            } finally { result.recycle() }
        } finally { original.recycle() }
    }
    @Test fun rgbChannelsAndRandomBatchesRespectTheSixOutputFileLimit() = runBlocking {
        val original = bitmap(Color.rgb(20, 40, 80))
        val bytes = ByteArrayOutputStream().use { original.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
        original.recycle()
        val source = LumoAttachment("color.png", document = LumoDocument.fromBytes(bytes, "image/png"))
        val channels = AssistantImageUtilities.execute(context, run("extract rgb channels from this image"), listOf(source))
        try {
            assertEquals(3, channels.size)
            channels.forEachIndexed { index, attachment ->
                val encoded = attachment.document!!.bytes; val bitmap = BitmapFactory.decodeByteArray(encoded, 0, encoded.size)
                try { assertEquals(listOf(20, 40, 80)[index], Color.red(bitmap.getPixel(0, 0))); assertEquals(Color.red(bitmap.getPixel(0, 0)), Color.blue(bitmap.getPixel(0, 0))) }
                finally { bitmap.recycle() }
            }
        } finally { channels.forEach(LumoAttachment::discard) }
        val batch = AssistantImageUtilities.execute(context, run("generate a random bitmap 2x2 count=3", emptyList()), emptyList())
        try { assertEquals(3, batch.size); assertEquals(3, batch.map { it.name }.distinct().size) }
        finally { batch.forEach(LumoAttachment::discard) }
        assertTrue(AssistantImageUtilities.decide("extract rgb channels from these images", List(3) { image() }) is AssistantImageUtilities.Decision.Clarify)
    }
    @Test fun oversizedQrPayloadCannotSilentlyCropItsEncodedMatrix() = runBlocking {
        val plan = AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.QR_CODE, listOf(128.0), text = "a".repeat(2000))
        assertTrue(AssistantImageUtilities.valid(plan))
        val failure = runCatching { AssistantImageUtilities.execute(context, plan, emptyList()) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure!!.message!!.contains("larger image"))
    }
    @Test fun originalPresetsRunTypedPipelinesWithoutChangingOriginal() = runBlocking {
        val original = bitmap(Color.RED, Color.GREEN, Color.BLUE)
        try {
            for (name in listOf("vintage", "clarity", "noir", "vivid", "soft")) {
                val plan = run("apply a $name filter to this image")
                assertEquals(AssistantImageUtilities.Operation.PRESET, plan.operation)
                val result = AssistantImageUtilities.transform(original, plan)
                try {
                    assertEquals(original.width, result.width)
                    if (name == "noir") assertEquals(Color.red(result.getPixel(0, 0)), Color.blue(result.getPixel(0, 0)))
                    assertEquals(Color.RED, original.getPixel(0, 0))
                } finally { result.recycle() }
            }
        } finally { original.recycle() }
    }
    @Test fun mergedInputsHaveACumulativeDecodedPixelBudget() = runBlocking {
        val original = Bitmap.createBitmap(1536, 1536, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val bytes = ByteArrayOutputStream().use { original.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
        original.recycle()
        val source = LumoAttachment("large.png", document = LumoDocument.fromBytes(bytes, "image/png"))
        val plan = run("overlay these images", listOf(source, source))
        val failure = runCatching { AssistantImageUtilities.execute(context, plan, listOf(source, source)) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure!!.message!!.contains("total no more than 4 megapixels"))
        assertArrayEquals(bytes, source.document!!.bytes)
    }
}
