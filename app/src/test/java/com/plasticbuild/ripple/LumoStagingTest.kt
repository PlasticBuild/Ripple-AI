package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class LumoStagingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun foregroundOnlyFixture() { ForegroundReplyFixture.pin(app) }
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val result = CoroutineScope(Dispatchers.Main.immediate).async { block() }
        withTimeout(10_000) { while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        result.await()
    }
    private fun awaitIdle(conversation: LumoConversation) = runBlocking {
        withTimeout(10_000) { while (conversation.busy) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
    }
    private fun awaitHome() = runBlocking {
        withTimeout(10_000) { while (LumoSupport.homeLoading) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
    }
    @Test fun emptyCameraRecipientRestoresExactIdentityAndProviderWithoutSending() {
        LumoSupport.clearHome(); LumoSupport.resetHome(app, ChatProvider.LOCAL)
        val url = LumoSupport.homeUrl(app)
        try {
            onMain { LumoSupport.prepareHomeAttachment(app, url) }
            LumoSupport.clearHome()
            LumoSupport.homeUrl(app); awaitHome()
            assertEquals(url, LumoSupport.homeUrl(app)); assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
            val restored = requireNotNull(LumoSupport.conversation(url))
            assertTrue(restored.messages.isEmpty()); assertEquals(0, restored.submitted)
            LumoSupport.finishHomeAttachment(app, url)
            assertFalse(app.getSharedPreferences("circle_custom", 0).contains("home_attachment_id"))
        } finally { LumoSupport.finishHomeAttachment(app, url); LumoSupport.clearHome() }
    }
    @Test fun deletedCameraRecipientIsNotRevived() {
        LumoSupport.clearHome(); LumoSupport.resetHome(app, ChatProvider.LOCAL)
        val url = LumoSupport.homeUrl(app); val id = requireNotNull(LumoSupport.currentHomeId())
        try {
            onMain { LumoSupport.prepareHomeAttachment(app, url) }
            LumoSupport.deleteHomeChat(app, id)
            assertFalse(app.getSharedPreferences("circle_custom", 0).contains("home_attachment_id"))
            LumoSupport.clearHome(); LumoSupport.homeUrl(app); awaitHome()
            assertNotEquals(url, LumoSupport.homeUrl(app))
        } finally { LumoSupport.clearHome() }
    }
    @Test fun attachmentLaunchRejectsChangedRecipientInsteadOfSavingNewProvider() {
        LumoSupport.clearHome(); LumoSupport.resetHome(app, ChatProvider.LOCAL)
        val original = LumoSupport.homeUrl(app)
        LumoSupport.resetHome(app, ChatProvider.LUMO)
        try {
            assertTrue(runCatching { onMain { LumoSupport.prepareHomeAttachment(app, original) } }.isFailure)
            assertEquals(ChatProvider.LUMO, LumoSupport.currentHomeProvider())
            assertFalse(app.getSharedPreferences("circle_custom", 0).contains("home_attachment_id"))
        } finally { LumoSupport.clearHome() }
    }
    @Test fun stageOwnsIndependentPhotoWithoutStartingInference() {
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        val bitmap = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(onMain { conversation.stageImage(bitmap, "Camera photo") })
            assertFalse(bitmap.isRecycled); bitmap.recycle()
            assertEquals("Camera photo", conversation.stagedAttachments.single().name)
            assertFalse(conversation.stagedAttachments.single().images.single().preview!!.isRecycled)
            assertFalse(conversation.busy); assertTrue(conversation.messages.isEmpty()); assertEquals(0, conversation.submitted)
            conversation.removeStagedAttachment(0); assertTrue(conversation.stagedAttachments.isEmpty())
        } finally { conversation.close(); if (!bitmap.isRecycled) bitmap.recycle() }
    }
    @Test fun sendingCombinesTypedInstructionAndStagedImageExactlyOnce() {
        // An unavailable provider fails before any network or native generation.
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.fromKey("custom_missing"))
        val bitmap = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(onMain { conversation.stageImage(bitmap) }); bitmap.recycle()
            assertTrue(conversation.send("Read only the Turkish words")); awaitIdle(conversation)
            assertTrue(conversation.stagedAttachments.isEmpty())
            assertEquals("Read only the Turkish words", conversation.messages.single().text)
            assertEquals(1, conversation.messages.single().attachments.size)
            conversation.retry(); awaitIdle(conversation)
            assertEquals(1, conversation.messages.size)
            assertNotNull(conversation.error)
        } finally { conversation.close(); if (!bitmap.isRecycled) bitmap.recycle() }
    }
    @Test fun recycledPhotoFailsWithoutLosingAnAlreadyStagedAttachment() {
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        val first = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        val invalid = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888).apply { recycle() }
        try {
            assertTrue(onMain { conversation.stageImage(first) })
            assertFalse(onMain { conversation.stageImage(invalid) })
            assertEquals(1, conversation.stagedAttachments.size); assertNotNull(conversation.error); assertFalse(conversation.busy)
        } finally { conversation.close(); first.recycle() }
    }
    @Test fun assistantStartsLocallyAndOutlivesOverlayCloseWithoutReplacingHome() {
        LumoSupport.clearHome(); LumoSupport.resetHome(app, ChatProvider.LUMO)
        val home = LumoSupport.homeUrl(app)
        val url = onMain { LumoSupport.createAssistantSession(app) }
        try {
            val conversation = requireNotNull(LumoSupport.conversation(url))
            conversation.start(); LumoSupport.endSession()
            assertSame(conversation, LumoSupport.conversation(url))
            assertEquals(ChatProvider.LOCAL, conversation.provider)
            assertTrue(conversation.messages.isEmpty()); assertFalse(conversation.busy)
            assertEquals(home, LumoSupport.homeUrl(app)); assertEquals(ChatProvider.LUMO, LumoSupport.currentHomeProvider())
        } finally { LumoSupport.closeAssistant(url); LumoSupport.clearHome() }
    }
    @Test fun explicitAssistantTransferKeepsUnsentPhotoAndDoesNotSendIt() {
        val url = onMain { LumoSupport.createAssistantSession(app) }
        val image = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        var destination: String? = null
        try {
            val original = requireNotNull(LumoSupport.conversation(url))
            assertTrue(onMain { original.stageImage(image, "Screen selection") }); image.recycle()
            destination = onMain { LumoSupport.transferAssistant(app, url, ChatProvider.LUMO) }
            val transferred = requireNotNull(LumoSupport.conversation(destination!!))
            assertNull(LumoSupport.conversation(url)); assertEquals(ChatProvider.LUMO, transferred.provider)
            assertEquals("Screen selection", transferred.stagedAttachments.single().name)
            assertFalse(transferred.stagedAttachments.single().images.single().preview!!.isRecycled)
            assertTrue(transferred.messages.isEmpty()); assertFalse(transferred.busy); assertEquals(0, transferred.submitted)
        } finally { destination?.let(LumoSupport::closeAssistant); LumoSupport.closeAssistant(url); if (!image.isRecycled) image.recycle() }
    }
    @Test fun explicitHomeTransferMovesUnsentPhotoAfterDurableHistorySave() {
        LumoSupport.clearHome(); LumoSupport.resetHome(app, ChatProvider.LUMO)
        val url = LumoSupport.homeUrl(app); val photo = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        try {
            val original = requireNotNull(LumoSupport.conversation(url))
            assertTrue(onMain { original.stageImage(photo) }); photo.recycle()
            LumoSupport.transferHome(app, ChatProvider.LOCAL); awaitHome()
            val next = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
            assertNotSame(original, next); assertEquals(ChatProvider.LOCAL, next.provider)
            assertTrue(original.stagedAttachments.isEmpty()); assertEquals(1, next.stagedAttachments.size)
            assertFalse(next.stagedAttachments.single().images.single().preview!!.isRecycled)
            assertTrue(next.messages.isEmpty()); assertFalse(next.busy)
        } finally { LumoSupport.clearHome(); if (!photo.isRecycled) photo.recycle() }
    }
    @Test fun failedHomeTransferPreservesUnsentPhotoAndOriginalProvider() {
        LumoSupport.clearHome(); LumoSupport.resetHome(app, ChatProvider.LUMO)
        val url = LumoSupport.homeUrl(app); val photo = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        try {
            val original = requireNotNull(LumoSupport.conversation(url))
            assertTrue(onMain { original.stageImage(photo) }); photo.recycle()
            LumoSupport.saveChat = { _, _ -> throw java.io.IOException("Disk full") }
            LumoSupport.transferHome(app, ChatProvider.LOCAL); awaitHome()
            assertEquals(url, LumoSupport.homeUrl(app)); assertEquals(ChatProvider.LUMO, original.provider)
            assertEquals(1, original.stagedAttachments.size); assertFalse(original.stagedAttachments.single().images.single().preview!!.isRecycled)
            assertNotNull(LumoSupport.homePersistenceError)
        } finally { LumoSupport.saveChat = { ctx, chat -> ChatHistoryStore.save(ctx, chat) }; LumoSupport.clearHome(); if (!photo.isRecycled) photo.recycle() }
    }

    @Test fun descriptionOnlyOfferedForCurrentSingleCrop() {
        val chat = LumoConversation(app, null, null)
        try {
            val crop = LumoMessage("user","Explain",listOf(LumoAttachment("selection",listOf(LumoImage("fixture")))))
            val reply = LumoMessage("assistant","No image")
            chat.messages.addAll(listOf(crop,reply))
            assertFalse(chat.canDescribeCrop(reply.id))
            chat.retainScreenSeed(crop.id)
            assertTrue(chat.canDescribeCrop(reply.id))
            assertFalse(chat.canDescribeCrop("stale"))
            chat.messages.add(LumoMessage("user","New topic"))
            assertFalse(chat.describeCropForLumo(reply.id))
        } finally { chat.close() }
    }
}

