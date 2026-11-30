package com.plasticbuild.ripple

import android.text.TextUtils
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

/** Real Chromium policy/reader-script fixtures with all network loads blocked. No provider request or native gesture. */
@RunWith(AndroidJUnit4::class)
class BraveSafeFormPolicyInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun oneFillDraftAndSameDocumentReaderGuardsStayOffline() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rippleBraveSafeFormFixture") == "true")
        val finished = AtomicInteger(); val result = AtomicReference<String?>()
        val show = mutableStateOf(true); var browser: WebView? = null
        compose.setContent {
            if (show.value) AndroidView(modifier = Modifier.fillMaxSize(), factory = { context -> WebView(context).also { view ->
                browser = view; view.settings.javaScriptEnabled = true; view.settings.blockNetworkLoads = true
                view.settings.allowFileAccess = false; view.settings.allowContentAccess = false
                view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) { finished.incrementAndGet() }
                }
            } }, onReset = null, onRelease = { view ->
                view.stopLoading(); view.destroy(); if (browser === view) browser = null
            })
        }
        compose.waitForIdle()
        val expected = "Synthetic approved request: 24 hooks, £24."
        val marker = "__rippleForm_offline_fixture"
        fun evaluate(script: String): JSONObject {
            result.set(null)
            compose.runOnUiThread { requireNotNull(browser).evaluateJavascript(script) { result.set(it) } }
            compose.waitUntil(5_000) { result.get() != null }
            return when (val row = JSONTokener(requireNotNull(result.get())).nextValue()) {
                is JSONObject -> row; is String -> JSONObject(row); else -> error("No structured fixture observation")
            }
        }
        fun load(draft: String = "", fieldAttributes: String = "", extra: String = "") {
            val before = finished.get()
            compose.runOnUiThread { requireNotNull(browser).loadDataWithBaseURL(AskBraveBrowser.LANDING_URL,
                "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body>" +
                    "<textarea id='tap-input-field' aria-label='Search' $fieldAttributes style='display:block;width:250px;height:80px' oninput='window.inputs++'>${TextUtils.htmlEncode(draft)}</textarea>" +
                    "<button class='tap-input-primary-button' aria-label='Ask' style='width:100px;height:50px' onclick='window.clicks++'>Ask</button>" +
                    "$extra<script>window.inputs=0;window.clicks=0;</script></body></html>",
                "text/html", "UTF-8", AskBraveBrowser.LANDING_URL) }
            compose.waitUntil(10_000) { finished.get() > before }
        }
        fun inspect(fill: Boolean) = evaluate(BraveTextFormPolicy.discovery(expected, fill, marker))
        fun field() = evaluate("JSON.stringify({value:document.querySelector('textarea').value,inputs:window.inputs,clicks:window.clicks})")
        val round = "<section class='tap-round is-complete'><div class='message user'><div class='user-bubble-text'>${TextUtils.htmlEncode(expected)}</div></div>" +
            "<div class='reasoning' aria-busy='false'></div><div class='message assistant llm-output'>A complete synthetic offline reply.</div>" +
            "<footer class='tap-round-footer'><button aria-label='Try again'>Try again</button></footer></section>"
        try {
            for (draft in listOf("Existing user draft", expected, " ")) for (fill in listOf(false, true)) {
                load(draft)
                assertEquals("blocked_existing_draft", inspect(fill).getString("state"))
                assertEquals(draft, field().getString("value")); assertEquals(0, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            }
            load(); assertEquals("ready_to_fill", inspect(false).getString("state"))
            evaluate("(()=>{document.querySelector('textarea').value='Draft added between passes';return JSON.stringify({done:true})})()")
            assertEquals("blocked_existing_draft", inspect(true).getString("state")); assertEquals(0, field().getInt("inputs"))

            load(); assertEquals("ready_to_fill", inspect(false).getString("state"))
            val filled = inspect(true)
            assertEquals("field_filled", filled.getString("state")); assertTrue(filled.getBoolean("fieldExact"))
            assertEquals(0, filled.getInt("roundsBefore")); assertEquals(0, filled.getInt("userBubblesBefore"))
            assertEquals(expected, field().getString("value")); assertEquals(1, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            // Ignore the fill acknowledgement and clear its field: neither pass can refill that document.
            evaluate("(()=>{document.querySelector('textarea').value='';return JSON.stringify({done:true})})()")
            assertEquals("settling", inspect(false).getString("state")); assertEquals("settling", inspect(true).getString("state"))
            assertEquals(1, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            // The exact top-level question can precede the site's Stop/reasoning controls.
            val waitingRound = "<section class='tap-round'><div class='message user'><div class='user-bubble-text'>${TextUtils.htmlEncode(expected)}</div></div></section>"
            evaluate("(()=>{document.body.insertAdjacentHTML('beforeend',${JSONObject.quote(waitingRound)});return JSON.stringify({done:true})})()")
            evaluate("(()=>{document.querySelector('.tap-round').style.opacity='0';return JSON.stringify({done:true})})()")
            assertEquals("settling", inspect(false).getString("state")); assertEquals("settling", inspect(true).getString("state"))
            assertEquals(1, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            evaluate("(()=>{document.querySelector('.tap-round').style.opacity='1';document.querySelector('.user-bubble-text').style.opacity='0';return JSON.stringify({done:true})})()")
            assertEquals("settling", inspect(false).getString("state")); assertEquals("settling", inspect(true).getString("state"))
            assertEquals(1, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            evaluate("(()=>{document.querySelector('.user-bubble-text').style.opacity='1';return JSON.stringify({done:true})})()")
            val pending = inspect(false)
            assertTrue(pending.getBoolean("documentMarked")); assertTrue(pending.getBoolean("uniqueOwnedRound"))
            assertFalse(pending.getBoolean("activationPresent")); assertEquals(1, pending.getInt("exactQuestions"))
            assertEquals("waiting", evaluate(BraveWebsiteDocumentGuard.script(expected, BraveWebsitePurpose.ANSWER, marker)).getString("state"))
            evaluate("(()=>{document.querySelector('.tap-round').outerHTML=${JSONObject.quote(round)};return JSON.stringify({done:true})})()")
            // A visible nested round/quoted user row is not another owned conversation turn.
            val nested = "<section class='tap-round'><div class='message user'><div class='user-bubble-text'>Nested synthetic quotation</div></div></section>"
            evaluate("(()=>{document.querySelector('.message.assistant.llm-output').insertAdjacentHTML('beforeend',${JSONObject.quote(nested)});return JSON.stringify({done:true})})()")
            val proof = inspect(false)
            assertEquals("blocked_prior_round", proof.getString("state"))
            assertTrue(proof.getBoolean("documentMarked")); assertTrue(proof.getBoolean("activationPresent"))
            assertTrue(proof.getBoolean("uniqueOwnedRound")); assertTrue(proof.getBoolean("attachmentsAbsent"))
            for (key in listOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions")) assertEquals(1, proof.getInt(key))
            assertEquals(1, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            assertEquals("complete", evaluate(BraveWebsiteDocumentGuard.script(expected, BraveWebsitePurpose.ANSWER, marker)).getString("state"))
            evaluate("(()=>{document.body.insertAdjacentHTML('beforeend',${JSONObject.quote(waitingRound)});return JSON.stringify({done:true})})()")
            val multiple = inspect(false)
            assertEquals("blocked_prior_round", multiple.getString("state")); assertEquals(2, multiple.getInt("rounds"))
            assertFalse(multiple.getBoolean("uniqueOwnedRound")); assertEquals(1, field().getInt("inputs")); assertEquals(0, field().getInt("clicks"))
            evaluate("(()=>{document.body.lastElementChild.remove();return JSON.stringify({done:true})})()")

            val wrongMarker = evaluate(BraveWebsiteDocumentGuard.script(expected, BraveWebsitePurpose.ANSWER, "different-marker"))
            assertEquals("refused", wrongMarker.getString("state")); assertEquals("page_origin", wrongMarker.getString("reason")); assertFalse(wrongMarker.has("text"))

            // Reload into a new document on the same URL: its old marker cannot authorize intake.
            load(extra = round)
            val replaced = evaluate(BraveWebsiteDocumentGuard.script(expected, BraveWebsitePurpose.ANSWER, marker))
            assertEquals("refused", replaced.getString("state")); assertFalse(replaced.has("text"))
            assertEquals("complete", evaluate(BraveWebsiteDocumentGuard.script(expected, BraveWebsitePurpose.ANSWER)).getString("state"))
            assertFalse(inspect(true).getBoolean("documentMarked")); assertEquals(0, field().getInt("inputs"))

            load(fieldAttributes = "maxlength='1'")
            assertEquals("blocked_field_limit", inspect(true).getString("state")); assertEquals(0, field().getInt("inputs"))
            for (attribute in listOf("disabled", "readonly", "aria-disabled='true'")) {
                load(fieldAttributes = attribute); assertEquals("wait", inspect(true).getString("state")); assertEquals(0, field().getInt("inputs"))
            }
            load(extra = "<div id='usage-metrics-notice'>Usage metrics <button aria-label='Close' onclick='window.clicks++'>Close</button></div>")
            assertEquals("blocked_notice_present", inspect(true).getString("state")); assertEquals(0, field().getInt("clicks")); assertEquals(0, field().getInt("inputs"))
        } finally {
            compose.runOnUiThread { browser?.stopLoading(); show.value = false }
            compose.waitForIdle()
        }
    }
}
