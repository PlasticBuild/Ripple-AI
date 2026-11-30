package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.BrowserAdBlockRecovery
import com.plasticbuild.ripple.BrowserPrivacy
import com.plasticbuild.ripple.BrowserPrivacySettings
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Page requests are intercepted. Real framework errors come from bounded loopback-only
 * failed loads, then are deliberately forwarded with the synthetic page's main-frame request.
 */
@RunWith(AndroidJUnit4::class)
class BrowserPrivacyUiInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val source = "https://ripple-browser-fixture.invalid/page"
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val originalPreferences = mutableMapOf<String, Boolean?>()
    @Before fun enableIsolatedRetryFixture() {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        listOf(BrowserPrivacySettings.KEY, BrowserPrivacySettings.RETRY_KEY).forEach { key ->
            originalPreferences[key] = if (prefs.contains(key)) prefs.getBoolean(key, true) else null
        }
        BrowserPrivacySettings.setEnabled(context, true)
        BrowserPrivacySettings.setAutomaticAdBlockRetry(context, true)
    }
    @After fun restoreExactBrowserPreferences() {
        val edit = context.getSharedPreferences("circle_custom", 0).edit()
        originalPreferences.forEach { (key, value) -> if (value == null) edit.remove(key) else edit.putBoolean(key, value) }
        edit.commit()
    }

    @Test fun retiredGhostShowsCloseAndNeverConstructsOrNavigatesAWebView() {
        val token = BrowserPrivacy.openGhostSession(); BrowserPrivacy.closeGhostSession(token)
        val created = AtomicInteger()
        compose.setContent { MaterialTheme {
            SearchBrowser(source, "Linked page", true, Modifier.fillMaxSize(),
                onCreated = { created.incrementAndGet() }, onDisposed = {}, onReturn = {}, chatSessionId = token)
        } }
        compose.waitForIdle()
        compose.onNodeWithText(BrowserPrivacy.RETIRED_MESSAGE).assertExists()
        compose.onNodeWithText("Close page").assertExists()
        assertEquals(0, created.get())
    }

    @Test fun blockedResourceThenSyntheticConnectionFailureRetriesOnceInTheSameGhostJar() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = BrowserPrivacySettings.enabled(context)
        val connectionFailure = platformError(WebViewClient.ERROR_CONNECT)
        val token = BrowserPrivacy.openGhostSession(); val shown = mutableStateOf(true)
        val browser = SyntheticPage(ad = true)
        BrowserPrivacySettings.setEnabled(context, true)
        try {
            compose.setContent { MaterialTheme { if (shown.value) {
                SearchBrowser(source, "Linked page", true, Modifier.fillMaxSize(),
                    onCreated = browser::install, onDisposed = {}, onReturn = {}, chatSessionId = token)
            } } }
            compose.waitForIdle()
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                compose.onNodeWithText(BrowserPrivacy.BLOCKED_MESSAGE).assertExists()
                assertEquals(0, browser.documents.get()); return
            }
            compose.waitUntil(10_000) { browser.finished.get() >= 1 && browser.blocked.get() >= 1 }
            var profile = ""
            compose.runOnUiThread {
                profile = WebViewCompat.getProfile(browser.view!!).name
                assertFalse(BrowserPrivacy.cookies(browser.view!!).acceptThirdPartyCookies(browser.view!!))
                browser.fail(connectionFailure)
            }
            compose.waitUntil(10_000) { browser.documents.get() == 2 && browser.finished.get() >= 2 }
            compose.onNodeWithText(BrowserAdBlockRecovery.NOTICE).assertExists()
            compose.runOnUiThread {
                assertEquals(profile, WebViewCompat.getProfile(browser.view!!).name)
                assertFalse(BrowserPrivacy.cookies(browser.view!!).acceptThirdPartyCookies(browser.view!!))
                browser.fail(connectionFailure)
            }
            compose.waitForIdle()
            assertEquals(2, browser.documents.get())
            assertTrue(BrowserPrivacySettings.enabled(context))
            compose.runOnUiThread { BrowserPrivacy.closeGhostSession(token) }
            compose.waitForIdle()
            compose.onNodeWithText(BrowserPrivacy.RETIRED_MESSAGE).assertExists()
        } finally {
            compose.runOnUiThread { shown.value = false; BrowserPrivacy.closeGhostSession(token) }
            compose.waitForIdle(); BrowserPrivacySettings.setEnabled(context, before)
        }
    }

    @Test fun disabledAutomaticRetryKeepsBlockingAfterASyntheticFailure() {
        val browser = SyntheticPage(ad = true); val shown = mutableStateOf(true)
        val connectionFailure = platformError(WebViewClient.ERROR_CONNECT)
        BrowserPrivacySettings.setAutomaticAdBlockRetry(context, false)
        try {
            compose.setContent { MaterialTheme { if (shown.value) {
                SearchBrowser(source, "Linked page", true, Modifier.fillMaxSize(), onCreated = browser::install, onDisposed = {})
            } } }
            compose.waitUntil(10_000) { browser.finished.get() >= 1 && browser.blocked.get() >= 1 }
            compose.runOnUiThread { browser.fail(connectionFailure) }
            compose.waitForIdle()
            assertEquals(1, browser.documents.get())
            assertTrue(BrowserPrivacySettings.enabled(context))
            compose.runOnUiThread { assertTrue(BrowserPrivacy.recoveryFor(browser.view!!)!!.shouldBlock()) }
        } finally { compose.runOnUiThread { shown.value = false }; compose.waitForIdle() }
    }

    @Test fun unblockedAndTlsFailuresNeverRetry() {
        val browser = SyntheticPage(ad = false); val shown = mutableStateOf(true)
        val connectionFailure = platformError(WebViewClient.ERROR_CONNECT)
        val tlsFailure = platformError(WebViewClient.ERROR_FAILED_SSL_HANDSHAKE)
        try {
            compose.setContent { MaterialTheme { if (shown.value) {
                SearchBrowser(source, "Linked page", true, Modifier.fillMaxSize(),
                    onCreated = browser::install, onDisposed = {})
            } } }
            compose.waitUntil(10_000) { browser.finished.get() >= 1 }
            compose.runOnUiThread { browser.fail(connectionFailure) }
            compose.waitForIdle(); assertEquals(1, browser.documents.get())
            compose.runOnUiThread {
                BrowserPrivacy.recoveryFor(browser.view!!)!!.resourceBlocked()
                browser.fail(tlsFailure)
            }
            compose.waitForIdle(); assertEquals(1, browser.documents.get())
        } finally { compose.runOnUiThread { shown.value = false }; compose.waitForIdle() }
    }

    /** Collect a framework-created error without reflection, mocks, or an external request. */
    private fun platformError(expectedCode: Int): WebResourceError {
        check(expectedCode == WebViewClient.ERROR_CONNECT || expectedCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE)
        val tls = expectedCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = listener.localPort
        val accepted = AtomicReference<Socket?>()
        val fixtureClosed = AtomicBoolean()
        val responderFailure = AtomicReference<Throwable?>()
        val responder = if (tls) Thread({
            try {
                // Chromium may retry a failed TLS handshake; service every attempt until cleanup.
                while (!fixtureClosed.get()) {
                    listener.accept().use { socket ->
                        accepted.set(socket)
                        if (fixtureClosed.get()) return@use
                        socket.soTimeout = 3_000
                        // A plaintext response to the TLS ClientHello produces a real protocol error;
                        // no certificate is trusted and no SSL handler is overridden.
                        if (socket.getInputStream().read() != -1) {
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                flush()
                            }
                        }
                    }
                    accepted.set(null)
                }
            } catch (failure: Throwable) {
                if (!listener.isClosed) responderFailure.set(failure)
            } finally { accepted.set(null) }
        }, "Ripple-browser-error-fixture").apply { isDaemon = true; start() } else null
        if (!tls) listener.close() // Reserve a fresh loopback port, then require connection refusal.
        val target = "${if (tls) "https" else "http"}://127.0.0.1:$port/ripple-error-fixture"
        val error = AtomicReference<WebResourceError?>()
        val ready = CountDownLatch(1)
        val probe = AtomicReference<WebView?>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            instrumentation.runOnMainSync {
                WebView(context).also { webView ->
                    probe.set(webView)
                    webView.settings.javaScriptEnabled = false
                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            request.url.toString() != target
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                            if (request.isForMainFrame && request.url.toString() == target && error.compareAndSet(null, failure)) ready.countDown()
                        }
                    }
                    webView.loadUrl(target)
                }
            }
            // The instrumentation thread waits; Chromium's UI-thread callbacks remain free.
            assertTrue("Loopback WebView error fixture did not complete within 10 seconds", ready.await(10, TimeUnit.SECONDS))
            assertNull("Loopback TLS responder failed", responderFailure.get())
            return requireNotNull(error.get()).also {
                assertEquals("WebView must produce the intended real loopback failure", expectedCode, it.errorCode)
            }
        } finally {
            fixtureClosed.set(true)
            runCatching { listener.close() }
            runCatching { accepted.getAndSet(null)?.close() }
            try {
                instrumentation.runOnMainSync {
                    probe.getAndSet(null)?.let { webView ->
                        try { webView.stopLoading() } finally { webView.destroy() }
                    }
                }
            } finally {
                responder?.join(1_000)
                assertFalse("Loopback responder must terminate during fixture cleanup", responder?.isAlive == true)
            }
        }
    }

    private class SyntheticPage(val ad: Boolean) {
        var view: WebView? = null
        private lateinit var actual: WebViewClient
        val documents = AtomicInteger(); val finished = AtomicInteger(); val blocked = AtomicInteger()
        fun install(webView: WebView) {
            view = webView; actual = webView.webViewClient
            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    actual.shouldInterceptRequest(view, request)?.let { blocked.incrementAndGet(); return it }
                    val body = if (request.isForMainFrame) {
                        documents.incrementAndGet()
                        "<!doctype html><html><head><meta name='viewport' content='width=device-width'></head><body>Private synthetic page" +
                            (if (ad) "<script src='https://doubleclick.net/ripple-fixture.js'></script>" else "") + "</body></html>"
                    } else ""
                    return WebResourceResponse(if (request.isForMainFrame) "text/html" else "text/javascript", "UTF-8", ByteArrayInputStream(body.toByteArray()))
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = actual.onPageStarted(view, url, favicon)
                override fun onPageCommitVisible(view: WebView, url: String?) = actual.onPageCommitVisible(view, url)
                override fun onPageFinished(view: WebView, url: String?) { actual.onPageFinished(view, url); finished.incrementAndGet() }
                override fun doUpdateVisitedHistory(view: WebView, url: String?, reload: Boolean) = actual.doUpdateVisitedHistory(view, url, reload)
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) = actual.onReceivedError(view, request, error)
            }
        }
        fun fail(error: WebResourceError) {
            val webView = requireNotNull(view)
            val target = requireNotNull(webView.url)
            // Only the request target is synthetic; this is the provider's actual error object.
            actual.onReceivedError(webView, object : WebResourceRequest {
                override fun getUrl() = Uri.parse(target)
                override fun isForMainFrame() = true
                override fun isRedirect() = false
                override fun hasGesture() = false
                override fun getMethod() = "GET"
                override fun getRequestHeaders() = emptyMap<String, String>()
            }, error)
        }
    }
}
