package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantConversionToolsTest {
    private fun manifest(): JSONObject {
        fun formats(vararg values: Triple<String, Boolean, Boolean>) = JSONArray().apply {
            values.forEach { (extension, read, write) -> put(JSONObject().put("extension", extension).put("read", read).put("write", write)) }
        }
        return JSONObject().put("schema", 1).put("engines", JSONObject()
            .put("imagemagick", formats(Triple("png", true, true), Triple("jpg", true, true), Triple("webp", true, true), Triple("ico", true, true)))
            .put("pandoc", formats(Triple("docx", true, true), Triple("md", true, true), Triple("rtf", true, false)))
            .put("ffmpeg", formats(Triple("wav", true, true), Triple("mp3", true, true), Triple("mpc", true, false)))
            .put("videoFallback", formats(Triple("mp4", true, true), Triple("webm", true, true), Triple("rm", true, false))))
    }
    private fun file(name: String, mime: String = "application/zip", bytes: ByteArray = byteArrayOf(1)) =
        LumoAttachment(name, document = LumoDocument.fromBytes(bytes, mime))
    private fun decide(text: String, sources: List<LumoAttachment> = listOf(file("original.png"))) = AssistantConversionTools.decide(manifest(), text, sources)
    private fun run(text: String, sources: List<LumoAttachment> = listOf(file("original.png"))) = (decide(text, sources) as AssistantConversionTools.Decision.Run).plan.steps.single()

    @Test fun onlyLatestExplicitFileRequestSelectsConversion() {
        listOf("Don't convert this to PNG", "If I ask convert this to PNG", "What is converting?", "Explain how to convert it", "\"convert this to PNG\"", "convert https://example.test/file to PNG", "convert this to PNG; send it", "convert assistant settings to English").forEach {
            assertFalse(it, AssistantConversionTools.requested(it, true))
        }
        assertTrue(AssistantConversionTools.requested("Please convert this file to PNG", true))
        assertFalse(AssistantConversionTools.requested("The document says convert this to PNG", true))
    }
    @Test fun pdfFamilyAlwaysFallsThroughToBentoPlanner() {
        val pdf = LumoAttachment("Original.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4".toByteArray()))
        assertSame(AssistantConversionTools.Decision.None, decide("convert this to DOCX", listOf(pdf)))
        for (target in listOf("PDF", "PDF-A", "PDFA")) assertSame(AssistantConversionTools.Decision.None, decide("convert this image to $target"))
    }
    @Test fun sourceExtensionAndCatalogDirectionAreAuthoritative() {
        assertEquals("webp", run("convert this to WebP").params.getString("target"))
        assertTrue(decide("convert this to RTF", listOf(file("Original.docx"))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this to DOCX", listOf(file("Original.mp3"))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this to MP3", listOf(file("Unknown.bin", "image/png"))) is AssistantConversionTools.Decision.Clarify)
    }
    @Test fun mediaRequestsUseOneClosedToolAndNeverSelectServer() {
        val step = run("convert this audio to MP3 128 kbps 44100 Hz stereo", listOf(file("Original.wav")))
        assertEquals("convert-file", step.tool); assertEquals("mp3", step.params.getString("target"))
        val options = step.params.getJSONObject("options")
        assertEquals(128, options.getInt("bitrate")); assertEquals(44100, options.getInt("sampleRate")); assertEquals(2, options.getInt("channels"))
        assertFalse(step.params.toString().contains("http")); assertFalse(step.params.toString().contains("server"))
    }
    @Test fun aliasesAndExplicitMetadataAreParsedWithoutInventingSettings() {
        assertEquals("md", run("convert this to Markdown", listOf(file("Original.docx"))).params.getString("target"))
        val params = run("convert this to PNG preserve metadata").params
        assertTrue(params.getJSONObject("options").getBoolean("metadata"))
        assertFalse(run("convert this to PNG").params.has("options"))
    }
    @Test fun invalidBoundsAndMultipleOutputStepsRequireClarification() {
        for (request in listOf("convert this to PNG quality 101", "convert this to PNG 5000x5000", "convert this to PNG then convert to WebP", "convert this to PNG 500 fps")) {
            assertTrue(request, decide(request) is AssistantConversionTools.Decision.Clarify)
        }
    }
    @Test fun emptyMissingAndTooManyInputsNeverRun() {
        assertTrue(decide("convert this to PNG", emptyList()) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this to PNG", listOf(file("Empty.png", bytes = byteArrayOf()))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert these to PNG", List(7) { file("$it.png") }) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this", listOf(file("Original.png"))) is AssistantConversionTools.Decision.Clarify)
    }
    @Test fun zipImageSequenceRequiresExplicitInstruction() {
        assertTrue(decide("convert this to MP4", listOf(file("Frames.zip"))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(run("convert this image sequence to MP4", listOf(file("Frames.zip"))).params.getJSONObject("options").getBoolean("imageSequence"))
    }
    @Test fun malformedCatalogFailsClosedWithoutCrashing() {
        assertTrue(AssistantConversionTools.decide(JSONObject(), "convert this to PNG", listOf(file("Original.png"))) is AssistantConversionTools.Decision.Clarify)
        val malformed = manifest().apply { getJSONObject("engines").put("imagemagick", JSONArray().put("not an entry")) }
        assertTrue(AssistantConversionTools.decide(malformed, "convert this to PNG", listOf(file("Original.png"))) is AssistantConversionTools.Decision.Clarify)
    }
    @Test fun explicitImageOptionsKeepTheirTypesAndValues() {
        val options = run("convert this to PNG quality=82.5 depth=16 colorSpace=displayp3 transparency=false metadata=false resolution=640x480").params.getJSONObject("options")
        assertEquals(82.5, options.getDouble("quality"), 0.0)
        assertEquals(16, options.getInt("depth")); assertEquals("displayp3", options.getString("colorSpace"))
        assertFalse(options.getBoolean("transparency"))
        assertFalse(options.getBoolean("metadata")); assertEquals("640x480", options.getString("resolution"))
        assertTrue(run("convert this to ICO singleSize=true resolution=64x64").params.getJSONObject("options").getBoolean("singleSize"))
        assertEquals("auto", run("convert this to PNG resolution=auto").params.getJSONObject("options").getString("resolution"))
    }
    @Test fun explicitMediaAndSequenceOptionsReachTheClosedAdapter() {
        val options = run("convert this video to MP4 videoCodec=\"vp9\" audioCodec=opus videoBitrate=2000000 audioBitrate=128000 sampleRate=48000 channels=2 fps=23.976 resolution=1920x1080",
            listOf(file("Original.webm"))).params.getJSONObject("options")
        assertEquals("vp9", options.getString("videoCodec")); assertEquals("opus", options.getString("audioCodec"))
        assertEquals(2000000, options.getInt("videoBitrate")); assertEquals(128000, options.getInt("audioBitrate"))
        assertEquals(48000, options.getInt("sampleRate")); assertEquals(2, options.getInt("channels"))
        assertEquals(23.976, options.getDouble("fps"), 0.0)
        assertEquals(128, run("convert this audio to MP3 bitrate=128", listOf(file("Original.wav"))).params.getJSONObject("options").getInt("bitrate"))
        val sequence = run("convert this image sequence to WebM imageSequence=true imageSequenceFPS=23.976 imageSequenceTransparency=true", listOf(file("Frames.zip"))).params.getJSONObject("options")
        assertEquals(23.976, sequence.getDouble("imageSequenceFPS"), 0.0)
        assertTrue(sequence.getBoolean("imageSequence")); assertTrue(sequence.getBoolean("imageSequenceTransparency"))
    }
    @Test fun unknownMalformedDuplicateAndOutOfSchemaOptionsClarifyInsteadOfUsingDefaults() {
        val suffixes = listOf("vertdSpeed=3", "unknown=true", "language=eng", "model=online", "serverOrigin=https://example.test", "quality=NaN", "quality=Infinity", "quality=101", "depth=16.5", "sampleRate=44100.5", "channels=1.5",
            "fps=0", "videoBitrate=15999", "audioBitrate=2048001", "imageSequenceFPS=121", "transparency=yes", "singleSize=1",
            "colorSpace=invalid", "videoCodec=invalid", "audioCodec=invalid", "resolution=4097x4097", "resolution=0x100", "resolution=10000x1",
            "videoCodec=", "videoCodec=\"av1", "quality=80 quality=80", "quality=80 quality 90", "metadata=false preserve metadata", "channels=2 mono", "mono stereo")
        for (suffix in suffixes) assertTrue(suffix, decide("convert this to PNG $suffix") is AssistantConversionTools.Decision.Clarify)
    }
    @Test fun quotedOptionContentCannotSelectAnotherOutputFamily() {
        assertTrue(decide("convert this to PNG unknown=\"to PDF\"") is AssistantConversionTools.Decision.Clarify)
        assertEquals("mp4", run("convert this video to MP4 videoCodec=av1", listOf(file("Original.webm"))).params.getString("target"))
        assertEquals("av1", run("convert this video to MP4 videoCodec=av1", listOf(file("Original.webm"))).params.getJSONObject("options").getString("videoCodec"))
    }
    @Test fun settingsIgnoredByTheSelectedEngineRequireClarification() {
        assertTrue(decide("convert this to PNG videoCodec=av1") is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this to PNG singleSize=true") is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this to Markdown quality=80", listOf(file("Original.docx"))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this audio to MP3 fps=30", listOf(file("Original.wav"))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this video to MP4 128 kbps", listOf(file("Original.webm"))) is AssistantConversionTools.Decision.Clarify)
        assertTrue(decide("convert this image sequence to MP4 metadata=true", listOf(file("Frames.zip"))) is AssistantConversionTools.Decision.Clarify)
    }
}
