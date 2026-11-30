package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

/** Opt-in real inference; no model is downloaded or user screenshot opened by these tests. */
@RunWith(AndroidJUnit4::class)
class LocalVisionInstrumentedTest {
    private fun paths(): Pair<String, String> {
        val arguments = InstrumentationRegistry.getArguments()
        val model = arguments.getString("modelPath")
        val projector = arguments.getString("projectorPath")
        assumeTrue("Provide local modelPath/projectorPath to run native inference", model != null && projector != null)
        return model!! to projector!!
    }
    @After fun release() = LocalVisionRuntime.release()

    @Test fun explicitOutputBudgetBoundsStreamingWithoutBreakingUtf8() = runBlocking {
        val (model, projector) = paths()
        val pieces = AtomicInteger(); val streamed = StringBuilder()
        val answer = withTimeout(300_000) {
            LocalVisionRuntime.generate(model, projector, "Follow the user request.",
                listOf(LocalVisionMessage("user", "Count the integers from 1 to 100, separated by commas.")),
                maxOutputTokens = 8) { pieces.incrementAndGet(); streamed.append(it) }
        }
        assertTrue(answer.isNotBlank()); assertEquals(answer, streamed.toString())
        assertTrue("Eight output tokens cannot emit more than eight stream pieces", pieces.get() in 1..8)
        assertFalse(answer.contains('\uFFFD'))
    }

    @Test fun actualTextGenerationStreamsAndRemembersSuppliedHistory() = runBlocking {
        val (model, projector) = paths()
        val streamed = StringBuilder()
        val answer = withTimeout(300_000) {
            LocalVisionRuntime.generate(model, projector, "Answer briefly and accurately.", listOf(
                LocalVisionMessage("user", "Remember this secret word: pineapple."),
                LocalVisionMessage("assistant", "I will remember pineapple."),
                LocalVisionMessage("user", "What is the secret word? Answer with that word only."),
            )) { streamed.append(it) }
        }
        Log.i("CTSLocalVisionTest", "Synthetic text answer: $answer")
        assertEquals(answer, streamed.toString())
        assertTrue(answer.lowercase().contains("pineapple"))
        assertFalse(answer.contains("<|im_"))
    }

    @Test fun actualVisionReadsSyntheticImage() = runBlocking {
        val (model, projector) = paths()
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val image = try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.drawRect(80f, 80f, 432f, 432f, Paint().apply { color = Color.RED })
            ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }
        } finally { bitmap.recycle() }
        val answer = withTimeout(300_000) {
            LocalVisionRuntime.generate(model, projector, "Describe the supplied image accurately and briefly.", listOf(
                LocalVisionMessage("user", "What color is the large square in the image? Answer with the color only.", listOf(image)),
            )) {}
        }
        Log.i("CTSLocalVisionTest", "Synthetic image answer: $answer")
        assertTrue("Expected red square, got: $answer", answer.lowercase().contains("red"))
    }

    @Test fun cancellationStopsNativeWorkAndNextRequestStillWorks() = runBlocking {
        val (model, projector) = paths()
        val pending = launch {
            LocalVisionRuntime.generate(model, projector, "Be helpful.", listOf(LocalVisionMessage("user", "Count every integer from 1 to 500."))) {}
        }
        delay(500)
        val cancellationMillis = measureTimeMillis { withTimeout(15_000) { pending.cancelAndJoin() } }
        Log.i("CTSLocalVisionTest", "Native cancellation joined after ${cancellationMillis}ms")
        val answer = withTimeout(300_000) {
            LocalVisionRuntime.generate(model, projector, "Answer in one word.", listOf(LocalVisionMessage("user", "Say hello."))) {}
        }
        assertTrue(answer.isNotBlank())
    }
}
