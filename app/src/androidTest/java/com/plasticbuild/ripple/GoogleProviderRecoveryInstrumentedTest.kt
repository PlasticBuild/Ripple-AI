package com.plasticbuild.ripple

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Fully local synthetic HTML/responses. Every resource is intercepted by this fixture;
 * no Google connection, credentials, user input, SSL override or production interception.
 * HTTP tests require actual WebView onReceivedHttpError callbacks, not fabricated callbacks. */
@RunWith(AndroidJUnit4::class)
class GoogleProviderRecoveryInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val page = "https://www.google.com/search?udm=50&q=ripple-local-fixture"
    private val pixel = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGP4DwQACfsD/fteaysAAAAASUVORK5CYII="

    private fun withPage(body: String, inspect: (WebView, AtomicInteger, ConcurrentLinkedQueue<GoogleHttpFailureObserver.Receipt>) -> Unit) {
        val shown = mutableStateOf(true)
        val browser = AtomicReference<WebView?>()
        val finished = AtomicInteger(); val callbacks = AtomicInteger()
        val accepted = ConcurrentLinkedQueue<GoogleHttpFailureObserver.Receipt>()
        val observer = GoogleHttpFailureObserver(); val owner = Any()
        compose.setContent {
            if (shown.value) AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                WebView(context).also { view ->
                    browser.set(view)
                    view.settings.javaScriptEnabled = true
                    view.settings.allowFileAccess = false; view.settings.allowContentAccess = false
                    view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                            val url = request.url.toString()
                            observer.requestStarted(owner, page, url, request.method)
                            val status = when (request.url.path) { "/ripple-fetch429", "/wrong-origin429" -> 429; "/ripple-xhr503" -> 503; else -> 200 }
                            val headers = mutableMapOf("Access-Control-Allow-Origin" to "https://www.google.com")
                            if (status == 429) headers["Retry-After"] = "7"
                            if (status == 503) headers["Retry-After"] = "11"
                            return WebResourceResponse("text/plain", "UTF-8", status,
                                if (status == 429) "Too Many Requests" else if (status == 503) "Service Unavailable" else "OK",
                                headers, ByteArrayInputStream("synthetic fixture only".toByteArray()))
                        }
                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                            callbacks.incrementAndGet()
                            val header = response.responseHeaders.orEmpty().entries.firstOrNull { it.key.equals("Retry-After", true) }?.value
                            observer.observe(response, page, request.url.toString(), request.isForMainFrame,
                                response.statusCode, header, owner, request.method)?.let(accepted::add)
                        }
                        override fun onPageFinished(view: WebView, url: String) { finished.incrementAndGet() }
                    }
                    view.loadDataWithBaseURL(page, "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body>$body</body></html>", "text/html", "UTF-8", page)
                }
            }, onReset = null, onRelease = { view -> view.stopLoading(); view.destroy(); browser.set(null) })
        }
        try {
            compose.waitUntil(10_000) { finished.get() > 0 && browser.get() != null }
            inspect(requireNotNull(browser.get()), callbacks, accepted)
        } finally { compose.runOnUiThread { shown.value = false }; compose.waitForIdle() }
    }

    @Test fun realFetchAndXhrHttpErrorsExposeRetryHeadersWhileWrongOriginRemainsExcluded() = withPage("""
        <script>
        fetch('/ripple-fetch429').catch(()=>{});
        const x=new XMLHttpRequest();x.open('POST','/ripple-xhr503');x.send('synthetic-only');
        fetch('https://example.invalid/wrong-origin429').catch(()=>{});
        </script>
    """) { _, callbacks, accepted ->
        compose.waitUntil(15_000) { callbacks.get() >= 3 && accepted.size >= 2 }
        assertEquals(setOf(429, 503), accepted.map { it.status }.toSet())
        assertEquals(setOf("7", "11"), accepted.map { it.retryAfter }.toSet())
        assertEquals("The unrelated origin must not contribute a provider hold", 2, accepted.size)
    }

    private fun read(view: WebView, filename: String): GoogleWebsitePhotoActions.Probe {
        val raw = AtomicReference<String?>()
        compose.runOnUiThread { view.evaluateJavascript(GoogleWebsitePhotoActions.probe(filename)) { raw.set(it) } }
        compose.waitUntil(5_000) { raw.get() != null }
        return GoogleWebsitePhotoActions.parse(requireNotNull(raw.get()))
    }
    private fun composer(chips: String) = """
        <div data-xid='aim-zero-state-input-plate'>
        <textarea aria-label='Ask anything' style='width:240px;height:48px'></textarea>
        $chips<button data-xid='input-plate-send-button' aria-label='Send'>Send</button></div>
    """
    private fun chip(name: String) = "<div role='button' title='$name' aria-label='$name' style='width:48px;height:48px'><img width='32' height='32' src='$pixel'></div>"

    @Test fun photoReviewReadsOnlyTheExactSingleReadyComposerChip() = withPage(composer(chip("crop-synthetic.jpg"))) { view, _, _ ->
        val first = read(view, "crop-synthetic.jpg")
        assertEquals("READY", first.state)
        assertTrue(first.document > 0); assertEquals("1x1", first.chip)
        assertEquals(first, read(view, "crop-synthetic.jpg"))
        assertEquals("BLOCKED", read(view, "foreign-photo.jpg").state)
    }

    @Test fun multiplePhotoChipsCannotBePromotedToAnOwnedResumableComposer() = withPage(
        composer(chip("crop-synthetic.jpg") + chip("foreign.jpg"))) { view, _, _ ->
        assertEquals("BLOCKED", read(view, "crop-synthetic.jpg").state)
    }
    @Test fun inlineChallengeBlocksComposerAndOffersVerificationWithoutLosingDraft() =
        withPage("<form id='captcha-form' style='width:120px;height:80px'>Test</form>" + composer("")) { view, _, _ ->
            val raw = AtomicReference<String?>()
            compose.runOnUiThread { view.evaluateJavascript(GoogleAiPage.readScript) { raw.set(it) } }
            compose.waitUntil(5000) { raw.get()!=null }
            val observation = GoogleAiPage.observation(requireNotNull(raw.get()))
            assertEquals("attention",observation.state)
            assertEquals("verification",observation.attentionReason)
            val owner = GoogleAiSearchState()
            owner.draft = "Keep my question"
            owner.error = GoogleWebsitePagePolicy.attention(observation.attentionReason).message
            assertTrue(owner.pauseForVerification(page,null,inlineUrl=page))
            assertEquals("Keep my question",owner.draft)
            assertNull(owner.pending)
        }
}

