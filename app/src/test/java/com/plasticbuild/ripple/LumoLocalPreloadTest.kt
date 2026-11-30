package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.After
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
class LumoLocalPreloadTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var image: Bitmap
    private var writes = 0
    @Before fun setup() {
        image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        LumoSupport.endSession()
        LumoSupport.saveChat = { _, _ -> writes++ }
        LocalVisionRuntime.stop(app)
    }
    @After fun cleanup() {
        LumoSupport.endSession()
        shadowOf(Looper.getMainLooper()).idle()
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        runBlocking { LocalVisionRuntime.userRequest(app) {} }
        image.recycle()
    }
    @Test fun pausedPreloadDoesNotDecodeSendOrPersistAnUnseenChat() {
        val url = requireNotNull(LumoSupport.preloadLocalImage(app, image))
        shadowOf(Looper.getMainLooper()).idle()
        val conversation = requireNotNull(LumoSupport.conversation(url))
        assertTrue(LocalVisionRuntime.paused.value)
        assertFalse(conversation.busy)
        assertTrue(conversation.messages.isEmpty())
        assertEquals(0, conversation.submitted)
        LumoSupport.cancelLocalPreload(url)
        assertNull(LumoSupport.conversation(url))
        assertEquals(0, writes)
    }
    @Test fun openingAnInterruptedPreloadCreatesAnExplicitRetrySession() {
        val old = requireNotNull(LumoSupport.preloadLocalImage(app, image))
        shadowOf(Looper.getMainLooper()).idle()
        val visible = LumoSupport.prepareLocalImage(app, image)
        assertNotEquals(old, visible)
        assertNull(LumoSupport.conversation(old))
        assertFalse(requireNotNull(LumoSupport.conversation(visible)).busy)
        assertEquals(0, writes)
    }
    @Test fun completedAnswerIsReusedWithoutSubmittingOrPersistingUntilViewed() {
        val url = requireNotNull(LumoSupport.preloadLocalImage(app, image))
        shadowOf(Looper.getMainLooper()).idle()
        val conversation = requireNotNull(LumoSupport.conversation(url))
        // A completed local backend answer; this test exercises its ownership,
        // not native inference or any network service.
        conversation.messages += LumoMessage("user", "Hidden visual instruction", displayText = null)
        conversation.messages += LumoMessage("assistant", "A red square.")
        LumoSupport.cancelLocalPreload(url) // Collapsing may retain the completed cache.
        assertSame(conversation, LumoSupport.conversation(url))
        assertEquals(0, writes)
        assertEquals(url, LumoSupport.prepareLocalImage(app, image))
        conversation.start()
        assertEquals(0, conversation.submitted)
        assertEquals(2, conversation.messages.size)
        LumoSupport.recordVisibleChat(app, url)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(conversation.isUnseenPreload())
        LumoSupport.cancelLocalPreload(url, discardCompleted = true)
        assertSame(conversation, LumoSupport.conversation(url))
    }
    @Test fun aDifferentCropDoesNotAdoptTheOldAnswer() {
        val first = requireNotNull(LumoSupport.preloadLocalImage(app, image))
        shadowOf(Looper.getMainLooper()).idle()
        val next = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try { assertNotEquals(first, LumoSupport.prepareLocalImage(app, next)) }
        finally { next.recycle() }
        LumoSupport.cancelLocalPreload(first, discardCompleted = true)
        assertNull(LumoSupport.conversation(first))
    }
    @Test fun optionalPreloadDoesNotEvictExistingScreenConversationsAtCapacity() {
        val chats = (1..3).map { LumoSupport.prepareLocalText(app, "Selection $it") }
        assertNull(LumoSupport.preloadLocalImage(app, image))
        chats.forEach { assertNotNull(LumoSupport.conversation(it)) }
        assertEquals(0, writes)
    }

    @Test fun onlinePreparationRequiresOptInAndResolvedPhotoPolicyWithoutEvictingOrPersisting() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        assertNull(run { SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT); LumoSupport.prepareOnlinePreload(app, image, ChatProvider.BRAVE) })
        SearchPreloadSettings.setEnabled(app, true)
        ChatRoutingSettings.setLocalOnly(app, true)
        assertNull(run { SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT); LumoSupport.prepareOnlinePreload(app, image, ChatProvider.BRAVE) })
        ChatRoutingSettings.setLocalOnly(app, false)
        OnlineMediaSettings.setAskEveryTime(app, true)
        assertNull(run { SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT); LumoSupport.prepareOnlinePreload(app, image, ChatProvider.LUMO) })
        OnlineMediaSettings.setAskEveryTime(app, false)
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        assertNull(run { SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT); LumoSupport.prepareOnlinePreload(app, image, ChatProvider.BRAVE) })
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        val prepared = requireNotNull(run { SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT); LumoSupport.prepareOnlinePreload(app, image, ChatProvider.BRAVE) })
        val chat = requireNotNull(LumoSupport.conversation(prepared))
        assertTrue(chat.isUnseenPreload()); assertTrue(chat.messages.isEmpty()); assertFalse(chat.busy)
        assertEquals(0, writes)
        LumoSupport.cancelLocalPreload(prepared, discardCompleted = true)
        assertNull(LumoSupport.conversation(prepared))
        val existing = (1..3).map { LumoSupport.prepareLocalText(app, "Capacity $it") }
        assertNull(run { SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT); LumoSupport.prepareOnlinePreload(app, image, ChatProvider.LUMO) })
        existing.forEach { assertNotNull(LumoSupport.conversation(it)) }
    }

    @Test fun openingAnUnfinishedPreloadCancelsItBeforeStartingAnExplicitSession() {
        val old = requireNotNull(LumoSupport.preloadLocalImage(app, image))
        val passive = requireNotNull(LumoSupport.conversation(old))
        assertTrue(passive.isUnseenPreload())
        assertFalse(passive.hasPreloadedAnswer())
        val visible = LumoSupport.prepareLocalImage(app, image)
        assertNotEquals(old, visible)
        assertNull(LumoSupport.conversation(old))
        val explicit = requireNotNull(LumoSupport.conversation(visible))
        assertFalse(explicit.isUnseenPreload())
        assertFalse(explicit.busy)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(passive.messages.isEmpty())
        assertEquals(0, writes)
    }
}
