package com.plasticbuild.ripple

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in live probe of the Google AI Mode entry page in a real WebView.
 * Runs only with `-e googleLiveProbe true`. Loads the exact startUrl the
 * Google AI broker uses, waits for the load to settle, evaluates the shared
 * gate-page script, and reports the final URL classification. No account, no
 * form submission, no history seeding: a read-only page observation.
 */
@RunWith(AndroidJUnit4::class)
class GoogleAiLiveProbeInstrumentedTest {

    @Test(timeout = 120000) fun aiModeEntryLoads() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("opt-in live test: -e googleLiveProbe true", args.getString("googleLiveProbe") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val viewRef = AtomicReference<WebView?>()
        val finished = CountDownLatch(1)
        val finalUrl = AtomicReference<String?>()
        val httpErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()

        instrumentation.runOnMainSync {
            val view = WebView(context)
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    finalUrl.set(url)
                    finished.countDown()
                }
                override fun onReceivedHttpError(view: WebView, request: android.webkit.WebResourceRequest,
                                                 response: android.webkit.WebResourceResponse) {
                    if (request.isForMainFrame) httpErrors.add("HTTP " + response.statusCode)
                }
            }
            viewRef.set(view)
            view.loadUrl("https://www.google.com/search?udm=50")
        }

        // Wait for the initial main-frame load; SPA redirects may follow.
        assertTrue("main frame never finished", finished.await(45, TimeUnit.SECONDS))
        Thread.sleep(10000)

        val gate = CompletableDeferred<String>()
        instrumentation.runOnMainSync {
            viewRef.get()?.evaluateJavascript("(()=>{ ${GoogleWebsitePagePolicy.verificationScript} return rippleGoogleGate; })()") { gate.complete(it ?: "null") }
        }
        val gateJson = runBlocking { withTimeout(15000) { gate.await() } }
        val landed = finalUrl.get()
        val classification = GoogleWebsitePagePolicy.unsupportedPage(landed)
        val composer = CompletableDeferred<String>()
        instrumentation.runOnMainSync {
            viewRef.get()?.evaluateJavascript(
                "({ta: !!document.querySelector('textarea'), body: document.body ? document.body.innerText.length : 0, udm: new URL(location.href).searchParams.get('udm')})"
            ) { composer.complete(it ?: "null") }
        }
        val composerJson = runBlocking { withTimeout(15000) { composer.await() } }
        android.util.Log.i("RippleGoogleProbe", "finalUrlClass=" + classification +
            " httpErrors=" + httpErrors + " gate=" + gateJson + " composer=" + composerJson)
        instrumentation.runOnMainSync { viewRef.get()?.destroy() }

        assertTrue("expected the AI Mode page with its composer, classified as " + classification +
            " gate=" + gateJson + " composer=" + composerJson,
            classification != GoogleWebsitePageFailure.VERIFICATION &&
                classification != GoogleWebsitePageFailure.LANDING_PAGE &&
                gateJson.contains("\"blocked\":false") &&
                composerJson.contains("\"ta\":true"))
    }
}

