package com.plasticbuild.ripple

import android.net.Uri
import android.webkit.WebResourceRequest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BrowserAdBlockTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun request(url: String, main: Boolean = false) = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = false
        override fun hasGesture() = main
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }
    @Test fun bundledHostsAndTheirSubdomainsAreBlockedAsResources() {
        listOf("https://doubleclick.net/ad.js", "https://sub.doubleclick.net/pixel", "https://GOOGLE-ANALYTICS.COM./collect").forEach {
            assertTrue(it, BrowserPrivacy.blockResource(app, request(it)))
        }
    }
    @Test fun mainDocumentsAreNeverReplacedByTheAdList() {
        assertFalse(BrowserPrivacy.blockResource(app, request("https://doubleclick.net/about/privacy.pdf", true)))
        assertFalse(BrowserPrivacy.blockResource(app, request("https://segment.com/docs", true)))
    }
    @Test fun hostBoundariesDoNotBlockRealDocumentsOrLookalikeSites() {
        listOf("https://example.com/document.pdf", "https://doubleclick.net.example.org/image.png",
            "https://notdoubleclick.net/style.css", "https://example.org/path/doubleclick.net").forEach {
            assertFalse(it, BrowserPrivacy.blockResource(app, request(it)))
        }
    }
    @Test fun disablingAllowsTheResourceWithoutChangingTheBundledRules() {
        BrowserPrivacySettings.setEnabled(app, false)
        assertFalse(BrowserPrivacy.blockResource(app, request("https://doubleclick.net/ad.js")))
        assertTrue(HostRules.blocked("https://doubleclick.net/ad.js"))
    }
    @Test fun enabledStateIsReadForLaterRequestsWithoutRecreatingBrowser() {
        val request = request("https://doubleclick.net/ad.js")
        assertTrue(BrowserPrivacy.blockResource(app, request))
        BrowserPrivacySettings.setEnabled(app, false); assertFalse(BrowserPrivacy.blockResource(app, request))
        BrowserPrivacySettings.setEnabled(app, true); assertTrue(BrowserPrivacy.blockResource(app, request))
    }
}
