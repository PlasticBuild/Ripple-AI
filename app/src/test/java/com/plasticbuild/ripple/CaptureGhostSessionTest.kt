package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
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
class CaptureGhostSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val selections = mutableListOf<SelectedTextSearchSession>()
    private val images = mutableListOf<Bitmap>()
    @Before fun setup() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
    }
    @After fun cleanup() {
        selections.forEach(SelectedTextSearchSession::close)
        LumoSupport.endSession(); shadowOf(Looper.getMainLooper()).idle()
        images.forEach(Bitmap::recycle)
    }
    private fun chat(url: String) = requireNotNull(LumoSupport.conversation(url))
    @Test fun selectedTextGhostNeverPreloadsOrCreatesPublicSearchRoutes() {
        SearchPreloadSettings.setEnabled(app, true)
        val selection = SelectedTextSearchSession("Exact selected words", "Local reference", ghost = true).also(selections::add)
        selection.prepareEnabled(app)
        assertTrue(selection.preparedEngines().isEmpty()); assertFalse(selection.launchNativeGoogle(app, explicitSend = true))
        assertNull(selection.prepare(app, "Google")); assertNull(selection.prepare(app, "Bing")); assertNull(selection.prepare(app, "TinEye"))
        listOf("Local AI", "Lumo").forEach { engine ->
            val url = requireNotNull(selection.prepare(app, engine)); val owner = chat(url)
            assertTrue(owner.ghost); assertTrue(owner.noLearning); assertTrue(owner.messages.isEmpty()); assertEquals(0, owner.submitted)
            assertEquals(url, selection.prepare(app, engine))
        }
        assertEquals(setOf("Local AI", "Lumo"), selection.preparedEngines())
    }
    @Test fun eachImageCacheRequiresTheActualPrivacyOwnerToMatch() {
        val image = Bitmap.createBitmap(8, 12, Bitmap.Config.ARGB_8888).also(images::add)
        val normal = LumoSupport.prepareLocalImage(app, image)
        val private = LumoSupport.prepareLocalImage(app, image, ghost = true)
        assertNotEquals(normal, private); assertFalse(chat(normal).ghost); assertTrue(chat(private).ghost)
        assertEquals(private, LumoSupport.prepareLocalImage(app, image, ghost = true))
        LumoSupport.closeSearchConversation(normal); LumoSupport.closeSearchConversation(private)
        LumoSupport.prepareImage(app, image, manualOnline = true); val onlineNormal = LumoSupport.currentUrl()
        LumoSupport.prepareImage(app, image, manualOnline = true, ghost = true); val onlinePrivate = LumoSupport.currentUrl()
        assertNotEquals(onlineNormal, onlinePrivate); assertFalse(chat(onlineNormal).ghost); assertTrue(chat(onlinePrivate).ghost)
        LumoSupport.prepareImage(app, image, manualOnline = true, ghost = true)
        assertEquals(onlinePrivate, LumoSupport.currentUrl())
    }
    @Test fun nativeDraftAndTextFactoriesCarryGhostAndExactCloseLeavesAnotherOwnerAlive() {
        val ordinary = LumoSupport.prepareLocalDraft(app)
        val private = LumoSupport.prepareLocalDraft(app, ghost = true)
        assertFalse(chat(ordinary).ghost); assertTrue(chat(private).ghost)
        LumoSupport.closeSearchConversation(private)
        assertNull(LumoSupport.conversation(private)); assertNotNull(LumoSupport.conversation(ordinary))
        val text = LumoSupport.prepareLocalText(app, "Selected", ghost = true)
        assertTrue(chat(text).ghost)
        LumoSupport.closeSearchConversation(text)
        LumoSupport.prepareText(app, "Selected", manualOnline = true, ghost = true)
        assertTrue(chat(LumoSupport.currentUrl()).ghost); assertTrue(chat(LumoSupport.currentUrl()).manualOnline)
    }
    @Test fun allDisabledNativeTabsStillAllowOnlyTheOwnedUnsentLocalGhostFallback() {
        EngineSupport.setEnabled(app, "Local AI", false); EngineSupport.setEnabled(app, "Lumo", false)
        assertFalse("Local AI" in SearchSupport.destinations(app))
        val selection = SelectedTextSearchSession("Selected reference", ghost = true).also(selections::add)
        val local = requireNotNull(selection.prepare(app, "Local AI"))
        assertTrue(chat(local).ghost); assertEquals(ChatProvider.LOCAL, chat(local).provider); assertEquals(0, chat(local).submitted)
        assertNull(selection.prepare(app, "Lumo")); assertNull(selection.prepare(app, "Google"))
    }
}
