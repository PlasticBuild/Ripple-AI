package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.lang.ref.WeakReference

/** Real registry eviction and delayed archives; preparation must never send a message. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ScreenChatPreparationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved = mutableListOf<StoredLumoChat>()
    private val textSessions = mutableListOf<SelectedTextSearchSession>()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val job = SupervisorJob()
        val result = CoroutineScope(job + Dispatchers.Main.immediate).async(block = block)
        try {
            withTimeout(10_000) { while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(5) } }
            result.await()
        } finally { job.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    @Before fun setup() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @After fun cleanup() {
        LumoSupport.saveChat = { _, record -> saved += record }
        try {
            textSessions.forEach(SelectedTextSearchSession::close)
            LumoSupport.endSession()
            onMain {
                try { LumoSupport.awaitRetiredSearchArchives() } catch (_: IOException) { }
                LumoSupport.retryPendingArchives(); LumoSupport.awaitRetiredSearchArchives()
            }
            assertFalse(LumoSupport.hasPendingArchives())
        } finally { LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) } }
    }
    private fun fillRegistry(): List<String> {
        val first = LumoSupport.prepareLocalDraft(app)
        requireNotNull(LumoSupport.conversation(first)).restore(listOf(
            LumoMessage("user", "Synthetic original selection"), LumoMessage("assistant", "Keep this original reply")), "Keep this draft")
        val second = LumoSupport.prepareBraveText(app, "Synthetic prepared selection", manualOnline = true)
        LumoSupport.prepareText(app, "Synthetic prepared selection", manualOnline = true)
        return listOf(first, second, LumoSupport.currentUrl())
    }
    private fun registrySize() = ReflectionHelpers.getField<Map<String, *>>(LumoSupport, "sessions").size

    @Test fun fourthImageAgentWaitsForRealArchiveAndKeepsTheExactUnsentCrop() = onMain {
        val previous = fillRegistry()
        val otherOwners = previous.drop(1).map { requireNotNull(LumoSupport.conversation(it)) }
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        LumoSupport.saveChat = { _, record -> entered.complete(Unit); release.await(); saved += record }
        val crop = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        try {
            val preparing = async { ScreenChatPreparation.prepare({ true }) { LumoSupport.prepareDuckImage(app, crop, manualOnline = true) } }
            entered.await()
            assertFalse(preparing.isCompleted); assertTrue(LumoSupport.hasPendingArchives())
            assertEquals(2, registrySize()); assertFalse(crop.isRecycled)
            release.complete(Unit)
            val url = requireNotNull(preparing.await())
            assertNotEquals(LumoSupport.PENDING_ARCHIVE_URL, url)
            val next = requireNotNull(LumoSupport.conversation(url))
            assertEquals(ChatProvider.DUCK, next.provider); assertEquals(3, registrySize())
            assertSame(crop, ReflectionHelpers.getField<WeakReference<Bitmap>>(next, "source").get())
            assertEquals(0, next.submitted); assertFalse(next.busy); assertTrue(next.messages.isEmpty())
            previous.drop(1).zip(otherOwners).forEach { (address, owner) -> assertSame(owner, LumoSupport.conversation(address)) }
            assertTrue(saved.any { it.draft == "Keep this draft" && it.messages.last().text == "Keep this original reply" })
        } finally { release.complete(Unit); crop.recycle() }
    }

    @Test fun selectedTextNeverCachesThePendingArchiveAndResumesItsExactInput() = onMain {
        fillRegistry()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        LumoSupport.saveChat = { _, record -> entered.complete(Unit); release.await(); saved += record }
        val selection = "Exact selected words & 中文\nsecond line"
        val session = SelectedTextSearchSession(selection, "Synthetic surrounding text").also(textSessions::add)
        try {
            assertEquals(LumoSupport.PENDING_ARCHIVE_URL, session.prepare(app, "Duck.ai"))
            assertFalse("A shared archive sentinel is never a prepared destination", "Duck.ai" in session.preparedEngines())
            entered.await()
            val preparing = async { ScreenChatPreparation.prepare({ true }) { session.prepare(app, "Duck.ai") } }
            yield(); assertFalse(preparing.isCompleted)
            release.complete(Unit)
            val url = requireNotNull(preparing.await())
            val next = requireNotNull(LumoSupport.conversation(url))
            assertEquals(selection, ReflectionHelpers.getField<String>(next, "selection"))
            assertFalse(next.systemPrompt().contains("Synthetic surrounding text"))
            assertEquals(url, session.prepare(app, "Duck.ai"))
            assertEquals(0, next.submitted); assertFalse(next.busy); assertTrue(next.messages.isEmpty())
        } finally { release.complete(Unit) }
    }

    @Test fun changedSelectionDuringArchiveCannotCreateOrAdoptALateSuccessor() = onMain {
        fillRegistry()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        LumoSupport.saveChat = { _, record -> entered.complete(Unit); release.await(); saved += record }
        var current = true; var factoryCalls = 0
        val preparing = async { runCatching { ScreenChatPreparation.prepare({ current }) {
            factoryCalls++; LumoSupport.prepareDuckText(app, "Synthetic original selected text")
        } } }
        try {
            entered.await(); current = false; release.complete(Unit)
            assertTrue(preparing.await().exceptionOrNull() is CancellationException)
            assertEquals(1, factoryCalls); assertEquals(2, registrySize())
        } finally { release.complete(Unit) }
    }

    @Test fun failedSaveRetainsArchiveAndNeverReturnsThePlaceholderOrCreatesAnotherOwner() = onMain {
        fillRegistry()
        LumoSupport.saveChat = { _, _ -> throw IOException("Synthetic archive failure") }
        var factoryCalls = 0
        val result = runCatching { ScreenChatPreparation.prepare({ true }) {
            factoryCalls++; LumoSupport.prepareDuckText(app, "Synthetic selected text")
        } }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(1, factoryCalls); assertEquals(2, registrySize()); assertTrue(LumoSupport.hasPendingArchives())
    }

    @Test fun localLoadingToDuckKeepsTheVisibleOwnerAndEvictsOnlyAnUnselectedOwner() = onMain {
        val previous = fillRegistry()
        val visible = requireNotNull(LumoSupport.conversation(previous[0]))
        val untouched = requireNotNull(LumoSupport.conversation(previous[2]))
        // A held local worker is represented by its actual observable busy state;
        // no model, network request or synthetic backend is started by this test.
        ReflectionHelpers.getField<androidx.compose.runtime.MutableState<Boolean>>(visible, "busy\$delegate").value = true
        val crop = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        try {
            val duck = requireNotNull(ScreenChatPreparation.prepare({ true }) {
                LumoSupport.prepareCaptureNative(app, ChatProvider.DUCK, bitmap = crop, protectingUrl = previous[0])
            })
            assertSame(visible, LumoSupport.conversation(previous[0])); assertTrue(visible.busy)
            assertEquals("Keep this draft", visible.draft); assertEquals("Keep this original reply", visible.messages.last().text)
            assertNull(LumoSupport.conversation(previous[1])); assertSame(untouched, LumoSupport.conversation(previous[2]))
            val target = requireNotNull(LumoSupport.conversation(duck))
            assertEquals(ChatProvider.DUCK, target.provider); assertEquals(0, target.submitted); assertFalse(target.busy)
            assertSame(crop, ReflectionHelpers.getField<WeakReference<Bitmap>>(target, "source").get())
            assertEquals(3, registrySize())
        } finally { ReflectionHelpers.getField<androidx.compose.runtime.MutableState<Boolean>>(visible, "busy\$delegate").value = false; crop.recycle() }
    }

    @Test fun passiveTextPreparationAtCapacityNeverEvictsOrChurnsTheVisibleDuckOwner() = onMain {
        val previous = fillRegistry()
        val session = SelectedTextSearchSession("Synthetic selected words").also(textSessions::add)
        val duck = requireNotNull(ScreenChatPreparation.prepare({ true }) {
            session.prepare(app, "Duck.ai", protectingUrl = previous[0])
        })
        val visible = requireNotNull(LumoSupport.conversation(duck))
        val remaining = ReflectionHelpers.getField<Map<String, LumoConversation>>(LumoSupport, "sessions").toMap()
        repeat(3) {
            assertNull(session.prepare(app, "Brave AI", protectingUrl = duck, passive = true))
            assertNull(session.prepare(app, "Local AI", protectingUrl = duck, passive = true))
        }
        assertSame(visible, LumoSupport.conversation(duck)); assertEquals(3, registrySize())
        remaining.forEach { (url, owner) -> assertSame(owner, LumoSupport.conversation(url)) }
        assertEquals(0, visible.submitted); assertFalse(visible.busy)
    }
}
