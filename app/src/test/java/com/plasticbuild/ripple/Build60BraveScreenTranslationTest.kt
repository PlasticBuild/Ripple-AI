package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual website broker, rendered-reply envelope and provider parser. Synthetic
 * replies only: no WebView, website, network, downloaded model or ML Kit worker. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Build60BraveScreenTranslationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val image = Bitmap.createBitmap(600, 240, Bitmap.Config.ARGB_8888)
    private val nodes = listOf(paragraph("first", "Le chat dort", 20), paragraph("second", "Le chien court", 130))

    private fun paragraph(id: String, text: String, y: Int): TextNode {
        var cursor = 0
        val words = text.split(' ').mapIndexed { index, word ->
            val start = cursor
            cursor += word.length + 1
            Word(word, index, start, start + word.length,
                RectF(10f + index * 100f, y.toFloat(), 100f + index * 100f, y + 50f))
        }
        return TextNode(id, text, Rect(10, y, 310, y + 50), words)
    }

    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        ChatRoutingSettings.setLocalOnly(app, true)
        runBlocking { ProviderRegistry.refresh(app) }
    }

    @After fun close() { image.recycle(); shadowOf(Looper.getMainLooper()).idle() }

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(15_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    private suspend fun <T> CoroutineScope.exchange(answer: String, selection: String? = null,
        operation: suspend () -> T): Result<T> {
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            ScreenOnlinePolicy.run(app, "ask_brave", copy = false, translate = true, selection = selection, explicit = true) {
                withContext(broker.requests) { BraveWebsiteTextSend.run { operation() } }
            }
        } }
        try {
            withTimeout(5_000) { while (broker.pending == null && !work.isCompleted) delay(1) }
            val pending = requireNotNull(broker.pending)
            assertEquals(BraveWebsitePurpose.SCREEN_TEXT, pending.purpose)
            assertTrue(pending.history.isEmpty()); assertTrue(pending.tools.isEmpty())
            assertNotNull(pending.prompt); assertNotNull(pending.sessionId)
            assertFalse(pending.query.contains("base64"))
            assertFalse(pending.query.contains("image_url"))
            // Exactly the production DOM reader's outer record. Its `text` is
            // the complete rendered answer, never a nested translation field.
            val envelope = JSONObject().put("state", "complete").put("text", answer).put("citations", JSONArray())
            val reply = BraveWebsiteContract.reply(envelope.toString())
            assertEquals(answer, reply.text)
            broker.accept(pending, reply)
            return work.await().also { assertNull(broker.pending); assertNull(broker.toolProposal) }
        } finally { broker.clearTransient(); work.cancelAndJoin() }
    }

    @Test fun structuredMultiParagraphTranslationSurvivesTheWebsiteEnvelopeAndKeepsLocalGeometry() = onMain {
        val answer = """{"words":[],"translations":[{"id":0,"text":"The cat sleeps."},{"id":1,"text":"The dog runs."}]}"""
        val result = exchange("```json\n$answer\n```") {
            ProviderScreenProcessor.process(app, "ask_brave", nodes, image, "French", "English",
                copy = false, translate = true, localOnly = false, sessionOptIn = true)
        }.getOrThrow()
        assertEquals(listOf("The cat sleeps.", "The dog runs."), result.translations.map { it.translated })
        assertEquals(nodes.map { it.bounds }, result.translations.map { it.box })
        assertEquals(nodes.map { it.fullText }, result.nodes.map { it.fullText })
        nodes.zip(result.nodes).forEach { (before, after) ->
            assertEquals(before.words.map { it.bounds }, after.words.map { it.bounds })
            assertEquals(before.words.map { it.index }, after.words.map { it.index })
        }
    }

    @Test fun plainWebsiteProseHasAStableFailureAndIsNeverPaintedAsTranslatedBoxes() = onMain {
        val result = exchange("The cat sleeps. SYNTHETIC_REPLY_SENTINEL") {
            ProviderScreenProcessor.process(app, "ask_brave", nodes, image, "French", "English",
                copy = false, translate = true, localOnly = false, sessionOptIn = true)
        }
        val failure = result.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(BraveScreenText.INVALID_REPLY, failure!!.message)
        assertFalse(failure.message.orEmpty().contains("SYNTHETIC_REPLY_SENTINEL"))
        assertFalse(failure.message.orEmpty().contains("java.lang.String"))
        assertEquals(listOf("Le chat dort", "Le chien court"), nodes.map { it.fullText })
    }

    @Test fun selectedTranslationAlsoPreservesStructuredTextThroughTheActualProvider() = onMain {
        val selection = "Le chat dort."
        val result = exchange("```json\n{\"translation\":\"The cat sleeps.\"}\n```", selection) {
            ProviderScreenProcessor.selection(app, "ask_brave", selection, localOnly = false, sessionOptIn = true)
        }.getOrThrow()
        assertEquals("The cat sleeps.", result)
    }

    @Test fun malformedWrongIdOrAmbiguousStructuredOutputCannotReplaceTheLocalTranslation() {
        for (raw in listOf(
            "The cat sleeps.",
            """{"words":[],"translations":[{"id":7,"text":"Wrong box"}]}""",
            """{"words":[],"translations":[{"id":0,"id":1,"text":"Ambiguous box"}]}""",
            """{"words":[],"translations":[{"id":0,"text":"First","text":"Second"}]}""",
            """{"words":[],"translations":[{"id":0,"text":"The cat sleeps."}]} trailing prose""",
            """{"words":[],"translations":[],"command":"run something"}"""
        )) {
            val failure = assertThrows(IOException::class.java) {
                BraveScreenText.screenAnswer(raw, nodes, image, "French", "English", copy = false, translate = true)
            }
            assertEquals(BraveScreenText.INVALID_REPLY, failure.message)
        }
    }
}
