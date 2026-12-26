package com.plasticbuild.ripple

import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ocr.TesseractEngine
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Same original PNG opened in Google Lens; no screen scraping or private photos. */
@RunWith(AndroidJUnit4::class)
class OcrComparisonInstrumentedTest {
    @Test fun syntheticMultilingualImageKeepsSeparateColumnsAndIgnoresDecoration() = runBlocking {
        assumeTrue("Pass -e ocrComparison true for the production OCR diagnostic",
            InstrumentationRegistry.getArguments().getString("ocrComparison") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.context.assets.open("ocr-comparison.png").use(BitmapFactory::decodeStream)
        val started = SystemClock.elapsedRealtime()
        try {
            val nodes = withTimeout(90_000) { TesseractEngine.extractText(instrumentation.targetContext, bitmap) }
            val words = nodes.flatMap { it.words }
            val report = JSONObject().put("elapsedMs", SystemClock.elapsedRealtime() - started)
                .put("width", bitmap.width).put("height", bitmap.height)
                .put("paragraphs", JSONArray().apply { nodes.forEach { node ->
                    put(JSONObject().put("text", node.fullText).put("bounds", node.bounds.flattenToString())
                        .put("words", JSONArray().apply { node.words.forEach { word ->
                            put(JSONObject().put("text", word.text).put("bounds", word.bounds.toString()))
                        } }))
                } })
            // Diagnostic only: retain raw model observations before admission/merging.
            // elapsedMs above remains the production scan, excluding this extra reader.
            val diagnosticStarted = SystemClock.elapsedRealtime()
            val rawLatin = runInterruptible(Dispatchers.Default) {
                val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    val result = Tasks.await(reader.process(InputImage.fromBitmap(bitmap, 0)), 60, TimeUnit.SECONDS)
                    JSONArray().apply { result.textBlocks.forEach { block -> block.lines.forEach { line ->
                        put(JSONObject().put("text", line.text)
                            .put("bounds", line.boundingBox?.flattenToString() ?: JSONObject.NULL)
                            .put("lineConfidence", line.confidence.takeIf { it.isFinite() } ?: JSONObject.NULL)
                            .put("words", JSONArray().apply { line.elements.forEach { element ->
                                val confidence = OcrAcceptance.confidence(element.confidence, line.confidence)
                                val bounds = OcrAcceptance.bounds(element.boundingBox, bitmap.width, bitmap.height)
                                put(JSONObject().put("text", element.text)
                                    .put("bounds", element.boundingBox?.flattenToString() ?: JSONObject.NULL)
                                    .put("wordConfidence", element.confidence.takeIf { it.isFinite() } ?: JSONObject.NULL)
                                    .put("effectiveConfidence", confidence.takeIf { it.isFinite() } ?: JSONObject.NULL)
                                    .put("boundsAccepted", bounds != null)
                                    .put("wordAccepted", OcrAcceptance.word(element.text, confidence, line.confidence, 0, line.elements.size))
                                    .put("score", CopyOcr.score(element.text, confidence, 0)))
                            } }))
                    } } }
                } finally { reader.close() }
            }
            report.put("rawLatinMs", SystemClock.elapsedRealtime() - diagnosticStarted).put("rawLatin", rawLatin)
            instrumentation.targetContext.filesDir.resolve("ocr-comparison-result.json").writeText(report.toString(2))
            Log.i("OcrComparison", "${nodes.size} paragraphs, ${words.size} words, ${report.getLong("elapsedMs")} ms")
            assertTrue("Fixture should produce readable text", words.isNotEmpty())
            val text = words.joinToString(" ") { it.text }
            assertTrue("Left column text missing", text.contains("Fresh", true))
            assertTrue("Right column text missing", text.contains("mountains", true))
            assertTrue("Turkish line missing", text.contains("etmek", true))
            // Joining the whole screen made "...DATA closer look" pass with the A missing.
            val heading = words.filter { it.bounds.centerY() in 196f..280f }.sortedBy { it.bounds.left }
            assertEquals("Heading must preserve the leading article", listOf("A", "closer", "look"), heading.map { it.text })
            assertTrue("Article must be selectable on its glyph, not in the following gap",
                heading.first().bounds.contains(90f, 239f))
            assertTrue("Separator between real words must survive admission", text.contains("Separate words / separate columns"))
            val decoration = RectF(90f, 1670f, 990f, 1750f)
            assertFalse("Gradient must not become selectable text", words.any { RectF.intersects(it.bounds, decoration) })
            val columnWords = words.filter { it.bounds.centerY() in 480f..730f }
            assertFalse("Word boxes must not bridge separate columns", columnWords.any { it.bounds.left < 430f && it.bounds.right > 650f })
        } finally { bitmap.recycle() }
    }
}
