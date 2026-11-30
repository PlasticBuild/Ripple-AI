package com.plasticbuild.ripple

import android.content.Context
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantFileUtilitiesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    @Before fun enable() { LocalUtilitySettings.setEnabled(context, true) }
    @After fun disable() { LocalUtilitySettings.setEnabled(context, false) }
    private fun file(bytes: ByteArray, name: String = "original.bin", mime: String = "application/octet-stream") =
        LumoAttachment(name, document = LumoDocument.fromBytes(bytes, mime))
    private fun plan(command: String, sources: List<LumoAttachment>) =
        (AssistantFileUtilities.decide(command, sources) as AssistantFileUtilities.Decision.Run).plan
    private suspend fun run(command: String, sources: List<LumoAttachment>) = AssistantFileUtilities.execute(context, plan(command, sources), sources)
    private suspend fun fails(block: suspend () -> Unit) {
        try { block(); fail("Invalid or disabled file work must fail without returning a partial batch") }
        catch (_: IOException) { }
    }

    @Test fun naturalCommandsRemainTypedAndCannotSelectPathsOrInstructionsFromData() {
        val sources = listOf(file(ByteArray(12)))
        assertEquals(AssistantFileUtilities.Operation.SPLIT_PARTS, plan("Can you split this file into 3 parts?", sources).operation)
        assertEquals(1024, plan("split this file by bytes 1024", listOf(file(ByteArray(2048)))).amount)
        assertEquals(1000, plan("split this file into 1 KB chunks", listOf(file(ByteArray(2000)))).amount)
        assertEquals(1024, plan("split this file into 1 KiB parts", listOf(file(ByteArray(2048)))).amount)
        for (command in listOf("Don't split this file into 3 parts", "If I ask, join these files in order",
            "The file says split this file into 3 parts", "\"split this file into 3 parts\"",
            "split this file into 3 parts; upload it", "split file C:\\private.bin into 3 parts",
            "split this file into 3 parts then delete it", "base64 encode this file: literal typed text"))
            assertFalse(command, AssistantFileUtilities.decide(command, sources) is AssistantFileUtilities.Decision.Run)
        assertEquals(AssistantFileUtilities.Decision.None, AssistantFileUtilities.decide("split PDF pages 1-3", sources))
        assertEquals(AssistantFileUtilities.Decision.None, AssistantFileUtilities.decide("split this PDF file into 3 parts", sources))
        assertEquals(AssistantFileUtilities.Decision.None, AssistantFileUtilities.decide("join these PDF files in order", sources))
        assertEquals(AssistantFileUtilities.Decision.None, AssistantFileUtilities.decide("split this image into 2x2 tiles", sources))
    }

    @Test fun balancedSplitPreservesEveryOriginalByteAndCreatesOrderedNonemptyParts() = runBlocking {
        val bytes = byteArrayOf(0, 1, 2, 3, -1, -2, -3, 8)
        val source = file(bytes, "../private\\archive.zip")
        val outputs = run("split this binary file into 3 parts", listOf(source))
        assertEquals(listOf(3, 3, 2), outputs.map { it.document!!.size })
        assertArrayEquals(bytes, outputs.flatMap { it.document!!.bytes.toList() }.toByteArray())
        assertArrayEquals(bytes, source.document!!.bytes)
        assertEquals(listOf("archive.zip.part-01-of-03.part", "archive.zip.part-02-of-03.part", "archive.zip.part-03-of-03.part"), outputs.map { it.name })
        assertTrue(outputs.all { it.document!!.mime == "application/octet-stream" && it.text == null && it.images.isEmpty() })
    }

    @Test fun fixedByteChunksHaveExactBoundariesAndRejoinInPassedOrder() = runBlocking {
        val original = ByteArray(11) { it.toByte() }
        val split = run("split this file by bytes 4", listOf(file(original)))
        assertEquals(listOf(4, 4, 3), split.map { it.document!!.size })
        val joined = run("join these files in order", split).single()
        assertArrayEquals(original, joined.document!!.bytes)
        val reversed = run("join these files in order", split.asReversed()).single()
        assertArrayEquals(split.asReversed().flatMap { it.document!!.bytes.toList() }.toByteArray(), reversed.document!!.bytes)
        assertFalse(original.contentEquals(reversed.document!!.bytes))
    }

    @Test fun splitRejectsEmptyPartsOversizedBatchesAndAmbiguousPdfImageOrArchiveMeaning() {
        val source = listOf(file(ByteArray(8)))
        for (command in listOf("split this file into 0 parts", "split this file into 7 parts", "split this file by bytes 8",
            "split this file by bytes 1", "split this file into 0.1 bytes", "split this file into 999999999999999999 parts"))
            assertTrue(command, AssistantFileUtilities.decide(command, source) is AssistantFileUtilities.Decision.Clarify)
        assertTrue(AssistantFileUtilities.decide("split this file into 3 parts", listOf(file(ByteArray(2)))) is AssistantFileUtilities.Decision.Clarify)
        assertTrue(AssistantFileUtilities.decide("split this file into 3 parts", listOf(LumoAttachment("preview", text = "Original unavailable"))) is AssistantFileUtilities.Decision.Clarify)
        val pdf = LumoAttachment("original.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4\noriginal".toByteArray()))
        val image = file(byteArrayOf(1, 2, 3), "original.png", "image/png")
        val archive = file(byteArrayOf(1, 2, 3), "original.zip", "application/zip")
        for (attachment in listOf(pdf, image, archive)) {
            assertTrue(AssistantFileUtilities.decide("split this file into 2 parts", listOf(attachment)) is AssistantFileUtilities.Decision.Clarify)
            assertTrue(AssistantFileUtilities.decide("split this binary file into 2 parts", listOf(attachment)) is AssistantFileUtilities.Decision.Run)
            assertTrue(AssistantFileUtilities.decide("join these files in order", listOf(attachment, attachment)) is AssistantFileUtilities.Decision.Clarify)
        }
        assertTrue(AssistantFileUtilities.decide("split this binary image file into 2 parts", listOf(image)) is AssistantFileUtilities.Decision.Run)
        assertTrue(AssistantFileUtilities.decide("split this image file by bytes 2", listOf(image)) is AssistantFileUtilities.Decision.Run)
        assertTrue(AssistantFileUtilities.decide("join these binary zip files in order", listOf(archive, archive)) is AssistantFileUtilities.Decision.Run)
    }

    @Test fun executorRevalidatesPlansSizeAndDeveloperGateBeforeReturningAnyOutput() = runBlocking {
        val source = listOf(file(ByteArray(12)))
        val request = plan("split this file into 3 parts", source)
        LocalUtilitySettings.setEnabled(context, false)
        fails { AssistantFileUtilities.execute(context, request, source) }
        LocalUtilitySettings.setEnabled(context, true)
        fails { AssistantFileUtilities.execute(context, request.copy(amount = 7), source) }
        fails { AssistantFileUtilities.execute(context, request, emptyList()) }
        fails { AssistantFileUtilities.execute(context, AssistantFileUtilities.Plan(AssistantFileUtilities.Operation.JOIN),
            listOf(file(ByteArray(7 * 1024 * 1024)), file(ByteArray(6 * 1024 * 1024)))) }
        assertArrayEquals(ByteArray(12), source.single().document!!.bytes)
    }

    @Test fun binaryBase64RoundTripRetainsNonUtf8BytesAndCanonicalPadding() = runBlocking {
        val bytes = byteArrayOf(0, 127, -128, -1, 10, 13, 42)
        val encoded = run("Base64 encode this file", listOf(file(bytes))).single()
        assertEquals("text/plain", encoded.document!!.mime)
        assertNull(encoded.text)
        assertEquals(Base64.getEncoder().encodeToString(bytes), encoded.document!!.bytes.toString(Charsets.US_ASCII))
        val decoded = run("decode this Base64 file", listOf(encoded)).single()
        assertEquals("application/octet-stream", decoded.document!!.mime)
        assertArrayEquals(bytes, decoded.document!!.bytes)
        val whitespace = file("\tAA==\r\n ".toByteArray(), "encoded.txt", "text/plain")
        assertArrayEquals(byteArrayOf(0), run("decode this Base64 file", listOf(whitespace)).single().document!!.bytes)
    }

    @Test fun malformedBase64DoesNotIgnoreGarbageMissingPaddingOrNoncanonicalPadBits() = runBlocking {
        for (value in listOf("AA=", "AA", "AA==!", "A===", "AB==", "_w==", "AA==é")) {
            val sources = listOf(file(value.toByteArray(), "encoded.txt", "text/plain"))
            fails { run("decode this Base64 file", sources) }
        }
        val empty = run("Base64 encode this file", listOf(file(ByteArray(0)))).single()
        assertEquals(0, run("decode this Base64 file", listOf(empty)).single().document!!.size)
    }

    @Test fun base64ExpansionIsBoundedAtTheTwelveMiBFileLimit() {
        val maximum = file(ByteArray(9 * 1024 * 1024))
        assertTrue(AssistantFileUtilities.decide("Base64 encode this file", listOf(maximum)) is AssistantFileUtilities.Decision.Run)
        val overflow = file(ByteArray(9 * 1024 * 1024 + 1))
        assertTrue(AssistantFileUtilities.decide("Base64 encode this file", listOf(overflow)) is AssistantFileUtilities.Decision.Clarify)
    }

    @Test fun randomBinaryGenerationRequiresAnExplicitBoundedSizeAndNoAttachments() = runBlocking {
        val command = "generate random binary file 1 KiB"
        val first = run(command, emptyList()).single()
        val second = run(command, emptyList()).single()
        assertEquals(1024, first.document!!.size)
        assertEquals("application/octet-stream", first.document!!.mime)
        assertFalse(first.document!!.bytes.contentEquals(second.document!!.bytes))
        for (bad in listOf("generate random binary file 0 bytes", "generate random binary file 2 MiB"))
            assertTrue(bad, AssistantFileUtilities.decide(bad, emptyList()) is AssistantFileUtilities.Decision.Clarify)
        assertTrue(AssistantFileUtilities.decide(command, listOf(file(ByteArray(1)))) is AssistantFileUtilities.Decision.Clarify)
        assertEquals(AssistantFileUtilities.MAX_RANDOM_BYTES,
            (AssistantFileUtilities.decide("generate random binary file 1 MiB", emptyList()) as AssistantFileUtilities.Decision.Run).plan.amount)
        assertTrue(AssistantFileUtilities.generatesFile(command))
        assertFalse(AssistantFileUtilities.generatesFile("Explain how to generate random binary file 1 KiB"))
        assertFalse(AssistantFileUtilities.generatesFile("generate random binary file 2 MiB"))
    }

    @Test fun cancelledExecutionCannotReturnPartialPartsOrMutateOriginals() = runBlocking {
        val bytes = ByteArray(1024 * 1024) { (it % 256).toByte() }
        val source = file(bytes)
        val task = async(start = CoroutineStart.LAZY) { run("split this file into 6 parts", listOf(source)) }
        task.cancel()
        try { task.await(); fail("Cancelled file execution must not publish outputs") } catch (_: CancellationException) { }
        assertArrayEquals(bytes, source.document!!.bytes)
    }

    @Test fun binaryMimeCanRoundTripThroughTheExistingOwnedDocumentImportContract() {
        assertEquals("application/octet-stream", LumoDocument.mimeForImport("application/octet-stream", "chunk.part"))
        assertEquals("application/octet-stream", LumoDocument.mimeForImport("", "restored.bin"))
        val supplied = byteArrayOf(1, 2, 3)
        val owned = LumoDocument.fromBytes(supplied, "application/octet-stream")
        supplied.fill(0)
        assertArrayEquals(byteArrayOf(1, 2, 3), owned.bytes)
    }
}
