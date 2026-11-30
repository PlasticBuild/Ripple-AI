package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Opt-in production-path diagnostics with synthetic data only. Run with
 * -e localScreenProcessing true after installing the optional model normally.
 * Never downloads a model, chooses a cloud provider, or reads a user screenshot.
 */
@RunWith(AndroidJUnit4::class)
class LocalScreenProcessingInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var optedIn = false

    @Before fun requireExplicitOptInAndInstalledModel() {
        assumeTrue("Pass -e localScreenProcessing true to run on-device screen inference",
            InstrumentationRegistry.getArguments().getString("localScreenProcessing") == "true")
        assumeTrue("Install the optional local model first; this test never downloads it",
            LocalModelManager.installedModel(context) != null)
        optedIn = true
    }

    @After fun releaseNativeResources() {
        if (optedIn) LocalVisionRuntime.release()
    }

    @Test fun realScreenCopyAndEnglishTranslationPreserveTextIdsAndGeometry() = runBlocking {
        val image = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 64f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val box = Rect().also { paint.getTextBounds("HELLO", 0, 5, it); it.offset(28, 105) }
        Canvas(image).apply { drawColor(Color.WHITE); drawText("HELLO", 28f, 105f, paint) }
        val wordBox = RectF(box)
        val node = TextNode("synthetic-hello", "HELLO", Rect(box),
            listOf(Word("HELLO", 0, 0, 5, RectF(wordBox))))
        val started = SystemClock.elapsedRealtime()
        try {
            // Deliberately use the production default inference callback. This covers
            // installed-model lookup, crop preparation, JPEG conversion, native
            // vision generation and strict JSON/ID parsing, not a fake model reply.
            val result = withTimeout(180_000) {
                LocalScreenProcessor.process(context, listOf(node), image, "en", "en",
                    copyEnabled = true, translationEnabled = true)
            }
            Log.i(TAG, "Screen answer: nodes=${result.nodes.map { it.fullText }}; " +
                "originals=${result.originals.map { it.original }}; translations=${result.translations.map { it.translated }}")
            assertEquals("en", result.source)
            assertEquals("en", result.target)
            assertEquals(1, result.nodes.size)
            val copied = result.nodes.single()
            assertEquals("Local IDs must not be replaced by generated IDs", node.id, copied.id)
            assertEquals("HELLO", copied.fullText)
            assertEquals(box, copied.bounds)
            assertEquals(1, copied.words.size)
            val word = copied.words.single()
            assertEquals("HELLO", word.text)
            assertEquals(0, word.index)
            assertEquals(0, word.startIndex)
            assertEquals(5, word.endIndex)
            assertEquals(wordBox, word.bounds)
            assertEquals(1, result.originals.size)
            assertEquals("HELLO", result.originals.single().original)
            assertEquals(box, result.originals.single().box)
            assertTrue("English already in English must not be replaced", result.translations.isEmpty())
            assertEquals("Caller-owned recognized text must remain intact", "HELLO", node.fullText)
            assertEquals("HELLO", node.words.single().text)
            assertEquals(box, node.bounds)
            assertEquals(wordBox, node.words.single().bounds)
            assertFalse("Processor must not recycle the caller's image", image.isRecycled)
        } catch (failure: Throwable) {
            Log.e(TAG, "Synthetic screen processing failed", failure)
            throw failure
        } finally {
            Log.i(TAG, "Screen processing elapsed_ms=${SystemClock.elapsedRealtime() - started}")
            image.recycle()
        }
    }

    @Test fun realSelectedTurkishTextTranslatesToEnglish() = runBlocking {
        val selected = "Merhaba dünya"
        val started = SystemClock.elapsedRealtime()
        try {
            val answer = withTimeout(180_000) { LocalScreenProcessor.translateSelection(context, selected) }
            Log.i(TAG, "Selected text answer: $answer")
            val words = Regex("[a-z]+").findAll(answer.lowercase(Locale.ROOT)).map { it.value }.toSet()
            assertTrue("Expected a greeting in English, got: $answer", words.any { it in setOf("hello", "hi", "greetings") })
            assertTrue("Expected 'world' in the translation, got: $answer", "world" in words)
            assertFalse("UTF-8 output must be valid", answer.contains('\uFFFD'))
            assertFalse("Model control tokens must not reach the selection", answer.contains("<|"))
            assertEquals("Merhaba dünya", selected)
        } catch (failure: Throwable) {
            Log.e(TAG, "Synthetic selected-text translation failed", failure)
            throw failure
        } finally {
            Log.i(TAG, "Selected translation elapsed_ms=${SystemClock.elapsedRealtime() - started}")
        }
    }

    private companion object { const val TAG = "CTSLocalScreenTest" }
}
