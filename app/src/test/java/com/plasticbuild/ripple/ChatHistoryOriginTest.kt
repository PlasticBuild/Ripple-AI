package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
import android.util.Base64
import androidx.compose.runtime.MutableState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ChatHistoryOriginTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val loaded = mutableListOf<StoredLumoChat>()
    /** Keep Main-owned save/load continuations runnable while actual IO finishes. */
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                delay(10)
            }
            operation.await()
        } } finally {
            owner.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private suspend fun awaitHome() = withTimeout(10_000) {
        while (LumoSupport.homeLoading) delay(10)
    }
    private suspend fun awaitArchives() = withTimeout(10_000) {
        while (LumoSupport.hasPendingArchives()) delay(10)
    }
    @Before fun setup(): Unit = onMain {
        LumoSupport.saveChat = { context, chat -> ChatHistoryStore.save(context, chat) }
        LumoSupport.retryPendingArchives(); awaitArchives()
        LumoSupport.clearHome()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatHistoryStore.deleteAll(app)
        LumoSupport.resetHome(app, ChatProvider.LUMO)
    }
    @After fun cleanup() = onMain {
        LumoSupport.saveChat = { context, chat -> ChatHistoryStore.save(context, chat) }
        LumoSupport.endSession(); LumoSupport.retryPendingArchives(); awaitArchives()
        LumoSupport.clearHome()
        loaded.forEach { it.messages.flatMap { it.attachments }.forEach(LumoAttachment::discard) }
        ChatHistoryStore.deleteAll(app)
    }
    private suspend fun load(id: String) = requireNotNull(ChatHistoryStore.load(app, id)).also { loaded += it }
    private fun record(origin: String = ChatOrigin.APP): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(UUID.randomUUID().toString(), "Example", now, now,
            listOf(LumoMessage("user", "A saved question")), origin = origin)
    }
    @Test fun everyOriginSurvivesManifestAndSummaryRoundTrip() = onMain {
        listOf(ChatOrigin.APP, ChatOrigin.SCREEN, ChatOrigin.ASSISTANT, ChatOrigin.LEGACY).forEach { origin ->
            val saved = record(origin); ChatHistoryStore.save(app, saved)
            assertEquals(origin, load(saved.id).origin)
            assertEquals(origin, ChatHistoryStore.chats.value.single { it.id == saved.id }.origin)
        }
    }
    @Test fun oldManifestsWithoutOriginRemainReadableWithoutGuessingProvenance() = onMain {
        val saved = record(); ChatHistoryStore.save(app, saved)
        val manifest = File(app.noBackupFilesDir, "lumo-chats/${saved.id}/chat.json")
        manifest.writeText(manifest.readText().replace("\"origin\":\"app\",", ""))
        assertEquals(ChatOrigin.LEGACY, load(saved.id).origin)
        ChatHistoryStore.refresh(app)
        assertEquals(ChatOrigin.LEGACY, ChatHistoryStore.chats.value.single().origin)
    }
    @Test fun categorizedAndUnifiedViewsKeepEveryProviderAndSortNewestWithinGroups() {
        val input = listOf(
            ChatSummary("1", "Older app", 1, 2, "", 0, provider = "local", origin = ChatOrigin.APP),
            ChatSummary("2", "Screen", 1, 5, "", 1, provider = "lumo", origin = ChatOrigin.SCREEN),
            ChatSummary("3", "New app", 1, 7, "", 0, provider = "custom_example", origin = ChatOrigin.APP),
            ChatSummary("4", "Earlier", 1, 9, "", 0, origin = ChatOrigin.LEGACY))
        assertEquals(listOf("4", "3", "2", "1"), ChatHistoryPresentation.groups(input, false).single().chats.map { it.id })
        val groups = ChatHistoryPresentation.groups(input, true)
        assertEquals(listOf(ChatOrigin.APP, ChatOrigin.SCREEN, ChatOrigin.LEGACY), groups.map { it.key })
        assertEquals(listOf("3", "1"), groups.first().chats.map { it.id })
        assertEquals(input.map { it.id }.toSet(), groups.flatMap { it.chats }.map { it.id }.toSet())
    }
    @Test fun customProviderNamesAndUnavailableProvidersRemainDistinct() {
        val record = ProviderRecord("custom_example", "My Gemini connection", ProviderKind.GEMINI)
        assertEquals(record.title, ChatHistoryPresentation.providerLabel(record.id, listOf(record)))
        assertTrue(ChatHistoryPresentation.providerLabel(record.id, emptyList()).contains("Unavailable assistant"))
        assertEquals("Local AI", ChatHistoryPresentation.providerLabel("local", emptyList()))
    }
    @Test fun overlayPhotoAndPartialReplyAreSavedWithoutHiddenInstructions() = onMain {
        LumoSupport.prepareText(app, "Screen selection")
        val url = LumoSupport.currentUrl(); val id = url.substringAfter("#circle-")
        val chat = requireNotNull(LumoSupport.conversation(url))
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888)
        val jpeg = ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it); Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) }
        chat.messages.add(LumoMessage("user", LumoConversation.INITIAL_IMAGE_PROMPT,
            listOf(LumoAttachment("Selected screen", listOf(LumoImage(jpeg, bitmap)))), null))
        ReflectionHelpers.getField<MutableState<String>>(chat, "streaming\$delegate").value = "An interrupted visible reply"
        LumoSupport.endSession(); awaitArchives()
        val saved = load(id)
        assertEquals(ChatOrigin.SCREEN, saved.origin)
        assertEquals("Selected screen area.", saved.messages.first().text)
        assertNull(saved.messages.first().displayText)
        assertEquals(jpeg, saved.messages.first().attachments.single().images.single().jpeg)
        assertEquals("An interrupted visible reply", saved.messages.last().text)
        assertFalse(File(app.noBackupFilesDir, "lumo-chats/$id/chat.json").readText().contains(LumoConversation.INITIAL_IMAGE_PROMPT))
        bitmap.recycle()
    }
    @Test fun stopKeepsVisiblePartialReplyOnceAndRestoredChatDoesNotSend() {
        val chat = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        chat.messages.add(LumoMessage("user", "Question"))
        ReflectionHelpers.getField<MutableState<String>>(chat, "streaming\$delegate").value = "Partial answer"
        chat.stop(); chat.stop()
        assertEquals(listOf("Question", "Partial answer"), chat.historyMessages().map { it.text })
        assertEquals("", chat.streaming)
        chat.start(); assertEquals(0, chat.submitted)
    }
    @Test fun archivedScreenChatCanBeCopiedToAnotherProviderWithoutSendingOrDeletingOriginal() = onMain {
        val photo = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888)
        val jpeg = ByteArrayOutputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it); Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) }
        val original = record(ChatOrigin.SCREEN).copy(messages = listOf(
            LumoMessage("user", "Selected screen area.", listOf(LumoAttachment("Crop", listOf(LumoImage(jpeg)))), null),
            LumoMessage("assistant", "Photo answer")))
        ChatHistoryStore.save(app, original)
        LumoSupport.openHomeChat(app, original.id, ChatProvider.LOCAL); awaitHome()
        val newId = requireNotNull(LumoSupport.currentHomeId())
        val active = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        active.start()
        assertNotEquals(original.id, newId)
        assertEquals(ChatProvider.LOCAL, active.provider)
        assertEquals(0, active.submitted); assertFalse(active.busy)
        assertEquals(jpeg, active.messages.first().attachments.single().images.single().jpeg)
        assertNull(active.messages.first().displayText)
        assertEquals(ChatOrigin.SCREEN, load(newId).origin)
        assertEquals("lumo", load(original.id).provider)
        photo.recycle()
    }
    @Test fun deletingTargetDuringAwaitedSourceSaveCannotAdoptItAfterward() = onMain {
        val currentId = requireNotNull(LumoSupport.currentHomeId())
        val current = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        current.messages.add(LumoMessage("user", "Keep this current conversation"))
        val target = record(); ChatHistoryStore.save(app, target)
        val saving = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        LumoSupport.saveChat = { context, chat ->
            if (chat.id == currentId) { saving.complete(Unit); release.await() }
            ChatHistoryStore.save(context, chat)
        }
        try {
            LumoSupport.openHomeChat(app, target.id)
            withTimeout(10_000) { while (!saving.isCompleted) delay(10) }
            LumoSupport.deleteHomeChat(app, target.id)
            release.complete(Unit); awaitHome()
            assertEquals(currentId, LumoSupport.currentHomeId())
            assertSame(current, LumoSupport.conversation(LumoSupport.homeUrl(app)))
        } finally { release.complete(Unit); LumoSupport.saveChat = { context, chat -> ChatHistoryStore.save(context, chat) } }
    }
}
