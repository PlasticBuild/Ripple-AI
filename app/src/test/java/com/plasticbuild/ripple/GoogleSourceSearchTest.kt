package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GoogleSourceSearchTest {
    @Test fun resultsContainOnlyHeadedExternalLinksAndNeverMenuOrScriptText() {
        val html = """<a href="/url?q=https%3A%2F%2Fexample.org%2Fnews&amp;sa=U"><h3>Example &amp; news</h3></a>
            <a href="https://www.google.com/settings"><h3>Settings</h3></a><a href="https://example.org/footer">Footer</a>
            <script><a href="https://evil.example"><h3>fake</h3></a></script>
            <a href="javascript:alert(1)"><h3>Unsafe</h3></a>
            <a href="https://secret@example.org/"><h3>Credentials</h3></a>"""
        assertEquals(listOf(GoogleSource("Example & news", "https://example.org/news")), GoogleSourceSearch.parse(html))
        assertTrue(GoogleSourceSearch.reference(GoogleSourceSearch.parse(html)).contains("NOT been read"))
    }
    @Test fun challengeAndConsentDocumentsNeverBecomeSources() {
        listOf("unusual traffic", "Before you continue to Google", "g-recaptcha").forEach {
            assertTrue(GoogleSourceSearch.parse("$it <a href='https://example.org'><h3>Title</h3></a>").isEmpty())
        }
    }
    @Test fun localOnlyDisabledGoogleAndExplicitPreferenceBlockSearchBeforeTransport() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        assertTrue(GoogleSourceSearch.enabled(app))
        ChatRoutingSettings.setLocalOnly(app, true); assertFalse(GoogleSourceSearch.allowed(app))
        ChatRoutingSettings.setLocalOnly(app, false); GoogleSourceSearch.setEnabled(app, false); assertFalse(GoogleSourceSearch.allowed(app))
    }
    @Test fun queryIsLiteralEncodedTextAndCannotAddArguments() {
        assertEquals("A & B? q=x", android.net.Uri.parse(GoogleSourceSearch.queryUrl("A & B? q=x")).getQueryParameter("q"))
        assertTrue(runCatching { GoogleSourceSearch.queryUrl("x\nprivate") }.isFailure)
    }
}
