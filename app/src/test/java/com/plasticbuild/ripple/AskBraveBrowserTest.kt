package com.plasticbuild.ripple

import android.net.Uri
import android.os.SystemClock
import com.plasticbuild.ripple.data.SearchEngine
import com.plasticbuild.ripple.data.isNativeChat
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AskBraveBrowserTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        app.getSharedPreferences("ui_prefs", 0).edit().clear().commit()
    }

    @Test fun anUpgradePreservesExplicitEngineChoicesAndRankWithRequestedDefaultsForMissingValues() {
        app.getSharedPreferences("ui_prefs", 0).edit().putString("search_engine_order", "Google,Lumo,TinEye,Google").commit()
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("engine_enabled_Ask Brave",false).commit()
        val priorGlobal = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val priorOrder = app.getSharedPreferences("ui_prefs", 0).all.toMap()
        assertEquals(listOf("Google", "Lumo", "Local AI", "Brave AI", "Duck.ai"), EngineSupport.orderedNames(app))
        assertFalse(EngineSupport.enabled(app, "TinEye"))
        assertNull(SearchEngine.fromName("TinEye"))
        assertFalse(EngineSupport.enabled(app, "Brave AI"))
        assertFalse("Brave AI" in SearchSupport.destinations(app))
        assertSame(SearchEngine.AskBrave, SearchEngine.fromName("Ask Brave"))
        assertFalse(SearchEngine.AskBrave.isNativeChat)
        assertEquals(priorGlobal, app.getSharedPreferences("circle_custom", 0).all)
        assertEquals(priorOrder, app.getSharedPreferences("ui_prefs", 0).all)
    }

    @Test fun enablingAndOrderingTheWebChoiceDoesNotSelectAnotherEngine() {
        assertTrue(EngineSupport.setEnabled(app, "Brave AI", true))
        app.getSharedPreferences("ui_prefs", 0).edit().putString("search_engine_order", "Ask Brave,Google,Ask Brave").commit()
        assertEquals("Brave AI", SearchEngine.ordered(app).first().name)
        assertEquals("Brave AI", SearchSupport.destinations(app).first())
        assertEquals(1, EngineSupport.orderedNames(app).count { it == "Brave AI" })
        assertTrue(EngineSupport.setEnabled(app, "Brave AI", false))
        assertFalse("Brave AI" in SearchSupport.destinations(app))
    }

    @Test fun selectedTextUsesOnlyThePublicAskPageAndExactEncodedQuestion() {
        val text = "red & blue? 中文\nselected text"
        val url = Uri.parse(SearchSupport.textUrl("Brave AI", text))
        assertEquals("https", url.scheme); assertEquals("search.brave.com", url.host)
        assertEquals("/ask", url.path); assertEquals(text, url.getQueryParameter("q"))
        assertEquals(setOf("q"), url.queryParameterNames); assertNull(url.fragment)
        assertNull(SearchSupport.textUrl("Brave AI", " "))
    }

    @Test fun ghostNeverAdmitsTheAskWebsiteOrItsOriginalImage() {
        val configured = listOf(SearchEngine.AskBrave, SearchEngine.Google, SearchEngine.LocalAI)
        assertEquals(configured, CaptureGhostPolicy.allowedEngines(configured, false))
        assertEquals(listOf(SearchEngine.LocalAI), CaptureGhostPolicy.allowedEngines(configured, true))
        assertSame(SearchEngine.LocalAI, CaptureGhostPolicy.destination(SearchEngine.AskBrave, configured, true))
        assertFalse(CaptureGhostPolicy.permitsExternalContent(true))
        assertFalse(CaptureGhostPolicy.permitsPassivePreparation(true))
        assertTrue(EngineSupport.setEnabled(app, "Brave AI", true))
        SelectedTextSearchSession("synthetic selected text", ghost = true).use { assertNull(it.prepare(app, "Brave AI")) }
    }

    @Test fun onlyExactHttpsAskPagesCanReceiveTheCrop() {
        assertEquals("https://search.brave.com/ask", DirectUploadPolicy.landingUrl("Brave AI"))
        listOf("https://search.brave.com/ask", "https://search.brave.com:443/ask/?q=synthetic").forEach {
            assertTrue(it, DirectUploadPolicy.allowedOrigin("Brave AI", it))
        }
        listOf("http://search.brave.com/ask", "https://search.brave.com.evil.test/ask", "https://evil.test/search.brave.com/ask",
            "https://person@search.brave.com/ask", "https://search.brave.com:8443/ask", "https://search.brave.com/search?q=synthetic",
            "https://search.brave.com/ask/linked-result", "https://search.brave.com/ask/../login", "https://search.brave.com/%61sk",
            "https://brave.ai/", "file:///ask", "https://search.brave.com/ask\\evil").forEach {
            assertFalse(it, DirectUploadPolicy.allowedOrigin("Brave AI", it))
        }
    }

    @Test fun theObservedImageAcceptListPermitsJpegWithoutChangingTheUserAgent() {
        assertTrue(DirectUploadPolicy.prefersDirectUpload("Brave AI"))
        assertTrue(DirectUploadPolicy.acceptsJpeg(arrayOf(".gif, .jpeg, .jpg, .png, .webp")))
        assertFalse(DirectUploadPolicy.acceptsJpeg(arrayOf("image/png")))
        assertEquals("synthetic mobile UA", DirectUploadPolicy.userAgent("Brave AI", true, "synthetic mobile UA"))
    }

    @Test fun cropAuthorizationCannotCrossProviderRevisionOrExpiry() {
        val consent = ScreenSearchConsent()
        assertFalse(consent.permits(true, "Brave AI", 4))
        consent.approve("Brave AI", 4)
        assertTrue(consent.permits(true, "Brave AI", 4))
        assertFalse(consent.permits(true, "Google", 4))
        assertFalse(consent.permits(true, "Brave AI", 5))
        consent.clear()
        assertFalse(consent.permits(true, "Brave AI", 4))
        fun allowed(engine: String = "Brave AI", revision: Int = 4, now: Long = 1000) =
            DirectUploadPolicy.matches("Brave AI", 4, 1000, engine, revision, AskBraveBrowser.LANDING_URL, now)
        assertTrue(allowed()); assertFalse(allowed(engine = "Google")); assertFalse(allowed(revision = 5))
        assertFalse(allowed(now = 999)); assertFalse(allowed(now = 1001 + DirectUploadPolicy.MAX_AGE_MS))
    }

    @Test fun confirmedCropIsOneUseAndCloseRetiresTheOwnedFile() {
        val file = File.createTempFile("ask-brave-", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())) }
        val uri = Uri.parse("content://${app.packageName}.fileprovider/search_upload/${file.name}")
        val upload = DirectImageUpload("Brave AI", 7, uri, file, SystemClock.elapsedRealtime(), "synthetic")
        try {
            assertNull(upload.consume("https://search.brave.com/search", "Brave AI", 7))
            assertNull(upload.consume(AskBraveBrowser.LANDING_URL, "Brave AI", 8))
            assertEquals(uri, upload.consume(AskBraveBrowser.LANDING_URL, "Brave AI", 7))
            assertNull(upload.consume(AskBraveBrowser.LANDING_URL, "Brave AI", 7))
        } finally { upload.close() }
        assertFalse(file.exists()); assertFalse(upload.canOffer(AskBraveBrowser.LANDING_URL, "Brave AI", 7))
    }
}
