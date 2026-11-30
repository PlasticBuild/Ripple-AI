package com.plasticbuild.ripple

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
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Rendered Chromium fixtures only. No Brave request, broker, cookies, owner history or network. */
@RunWith(AndroidJUnit4::class)
class BraveWebsiteProviderErrorInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun exactCurrentRoundProviderErrorAndProtectedContentBoundaries() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rippleBraveProviderErrorFixture") == "true")
        val finished = AtomicInteger()
        val result = AtomicReference<String?>()
        var browser: WebView? = null
        val showBrowser = mutableStateOf(true)
        compose.setContent {
            if (showBrowser.value) AndroidView(modifier = Modifier.fillMaxSize(), factory = { context -> WebView(context).also { view ->
                browser = view
                view.settings.javaScriptEnabled = true
                view.settings.blockNetworkLoads = true
                view.settings.allowFileAccess = false
                view.settings.allowContentAccess = false
                view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) { finished.incrementAndGet() }
                }
            } }, onReset = null, onRelease = { view ->
                view.stopLoading(); view.destroy(); if (browser === view) browser = null
            })
        }
        compose.waitForIdle()
        val question = "Synthetic current question"
        val status = "<div role='alert'>Something went wrong <button>Try again</button></div>"
        fun round(extra: String = "", currentQuestion: String = question, complete: Boolean = true,
            busy: Boolean = false, retry: Boolean = true): String =
            "<section class='tap-round${if (complete) " is-complete" else ""}'>" +
                "<div class='message user'><div class='user-bubble-text'>$currentQuestion</div></div>" +
                "<div class='reasoning' aria-busy='$busy'></div>$extra" +
                "<footer class='tap-round-footer'>${if (retry) "<button aria-label='Try again'>Try again</button>" else ""}</footer></section>"
        fun inspect(body: String, expected: String = question, url: String = AskBraveBrowser.LANDING_URL): JSONObject {
            val prior = finished.get()
            result.set(null)
            compose.runOnUiThread {
                requireNotNull(browser).loadDataWithBaseURL(url,
                    "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body>$body</body></html>",
                    "text/html", "UTF-8", url)
            }
            compose.waitUntil(10_000) { finished.get() > prior }
            compose.runOnUiThread {
                requireNotNull(browser).evaluateJavascript(BraveWebsiteContract.readerScript(expected)) { result.set(it) }
            }
            compose.waitUntil(5_000) { result.get() != null }
            return when (val row = JSONTokener(requireNotNull(result.get())).nextValue()) {
                is JSONObject -> row
                is String -> JSONObject(row)
                else -> error("Reader did not return a structured fixture observation")
            }
        }
        fun waitAt(body: String, phase: String, expected: String = question) {
            val row = inspect(body, expected)
            assertEquals("waiting", row.getString("state")); assertEquals(phase, row.getString("phase"))
            assertFalse(row.has("reason")); assertFalse(row.has("text"))
        }
        try {
            // The real witness identifies the union, not which member matched.
            // Each synthetic member proves the same narrow semantic boundary.
            for (attribute in listOf("role='alert'", "class='error'", "class='error-message'", "class='message error'", "class='alert'")) {
                val row = inspect(round("<div $attribute>Something went wrong <button>Try again</button></div>"))
                assertEquals(setOf("state", "reason"), row.keys().asSequence().toSet())
                assertEquals("refused", row.getString("state")); assertEquals("provider_error", row.getString("reason"))
            }
            val normalized = inspect(round("<div role='alert'>Something\n went wrong    Try again</div>"))
            assertEquals("provider_error", normalized.getString("reason"))
            // A valid current answer always owns completion, even beside provider-like status.
            val answer = inspect(round(status + "<div class='message assistant llm-output'>A valid complete synthetic answer.</div>"))
            assertEquals("complete", answer.getString("state"))
            assertEquals("A valid complete synthetic answer.", answer.getString("text"))
            assertFalse(answer.has("reason"))

            waitAt(round(), "answer")
            waitAt(round("<div role='alert'>Something went wrong</div>"), "answer")
            waitAt(round("<div role='alert'>An unrelated error Try again</div>"), "answer")
            waitAt(round(status + status), "answer")
            waitAt(round("<div style='display:none'>$status</div>"), "answer")
            waitAt(round("<div style='opacity:0'>$status</div>"), "answer")
            waitAt(round("<div class='message assistant llm-output' style='display:none'>Delayed output.</div>" + status), "answer")
            for (tag in listOf("blockquote", "q", "pre", "code")) waitAt(round("<$tag>$status</$tag>"), "answer")
            waitAt(round("<div class='reasoning'>$status</div>"), "answer")
            waitAt(round("<div class='message assistant'>$status</div>"), "answer")
            waitAt(round("<section class='tap-round'>$status</section>"), "answer")
            waitAt(round(status, currentQuestion = "Earlier question") + round(), "answer")
            waitAt(round(status, currentQuestion = "Another current question"), "question")
            waitAt(round(currentQuestion = status), "answer", expected = "Something went wrong Try again")
            waitAt(round("<div role='alert'>$status<code>quoted data</code></div>"), "answer")
            waitAt(round(status, complete = false), "completion")
            waitAt(round(status, busy = true), "completion")
            waitAt(round(status, retry = false), "completion")
            waitAt(round(status) + "<button aria-label='Stop generating'>Stop</button>", "completion")
            val origin = inspect(round(status), url = "https://example.invalid/ask")
            assertEquals("refused", origin.getString("state")); assertEquals("page_origin", origin.getString("reason"))
        } finally {
            compose.runOnUiThread { browser?.stopLoading() }
            compose.runOnUiThread { showBrowser.value = false }
            compose.waitForIdle()
        }
    }
}
