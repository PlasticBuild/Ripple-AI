package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BoundedHtmlTest {
    @Test fun currentBraveDdgAndGoogleHeadingsKeepEntitiesWithoutHiddenText() {
        val brave = "<a href='https://example.org/a?x=1&amp;y=2'><div>Site chrome</div>" +
            "<div class='title search-snippet-title svelte-example'>Android &amp; documentation <span hidden>secret</span></div></a>"
        assertEquals(listOf(PublicHtmlLink("Android & documentation", "https://example.org/a?x=1&y=2")), BoundedHtml.links(brave, OnlineSource.BRAVE))
        val ddg = "<a class=result-link href='https://example.org/'>A &#38; B</a>" +
            "<a class='result__a' hidden href='https://secret.example/'>Secret</a>"
        assertEquals(listOf(PublicHtmlLink("A & B", "https://example.org/")), BoundedHtml.links(ddg, OnlineSource.DUCKDUCKGO))
        val google = "<a href='/url?q=https%3A%2F%2Fexample.org'><div role='heading'>A &#x26; B</div></a>"
        assertEquals(listOf(PublicHtmlLink("A & B", "/url?q=https%3A%2F%2Fexample.org")), BoundedHtml.links(google, OnlineSource.GOOGLE))
    }
    @Test fun rawScriptsStylesCommentsAndExcludedElementsCannotBecomeEvidence() {
        val fake = "<a class='result-link' href='https://secret.example/'>Secret</a>"
        val html = "<!--$fake--><script>if (x < 7) {$fake}</script><style>$fake</style>" +
            "<template>$fake</template><noscript>$fake</noscript><div aria-hidden='true'>$fake</div>" +
            "<div style='display: none'>$fake</div><div style='visibility: hidden'>$fake</div>" +
            "<a class='result-link' href='https://example.org/'>Visible</a>"
        assertEquals(listOf(PublicHtmlLink("Visible", "https://example.org/")), BoundedHtml.links(html, OnlineSource.DUCKDUCKGO))
        assertEquals("Visible", BoundedHtml.text(html, 6000))
        assertTrue(BoundedHtml.text("<script/>$fake", 6000).isEmpty())
        assertTrue(BoundedHtml.links("<style>$fake", OnlineSource.DUCKDUCKGO).isEmpty())
    }
    @Test fun mainPageTextExcludesChromeAndPreservesBoundedUnicode() {
        val html = "<header>Menu</header><main><h1>News &amp; facts</h1><p>Useful text.</p>" +
            "<p hidden>Hidden</p><form>Private input</form></main><footer>Footer</footer>"
        assertEquals("News & facts Useful text.", BoundedHtml.text(html, 6000))
        assertEquals("Türkçe & 日本語 😀", BoundedHtml.plain("Türkçe &amp; 日本語 &#x1f600;", 100))
        assertEquals(100, BoundedHtml.text("<main>${"x".repeat(200)}</main>", 100).length)
    }
    @Test fun repeatedUnclosedOpenersAndLongTagsHaveBoundedForwardWork() {
        val adversarial = listOf("<script>".repeat(100_000), "<style>".repeat(100_000),
            "<a href='https://example.org/'><h3>Title".repeat(20_000), "<main>".repeat(100_000),
            "<a class='${"x".repeat(100_000)}'>")
        for (html in adversarial) {
            var checks = 0
            assertTrue(BoundedHtml.links(html, OnlineSource.BRAVE) { checks++ }.isEmpty())
            assertTrue("$checks checkpoints for ${html.length} characters", checks <= html.length / 128 + 200)
            checks = 0
            assertTrue(BoundedHtml.text(html, 6000) { checks++ }.isEmpty())
            assertTrue("$checks checkpoints for ${html.length} characters", checks <= html.length / 128 + 200)
        }
    }
    @Test fun cancellationIsObservedWhileSkippingLargeRawBlocksAndScanningText() {
        val cancelled = CancellationException("Stopped")
        listOf("<script>${"x".repeat(500_000)}</script><main>Visible</main>",
            "<main>${"x".repeat(500_000)}</main>").forEach { html ->
            var checks = 0
            val failure = runCatching { BoundedHtml.text(html, 6000) { if (++checks == 8) throw cancelled } }.exceptionOrNull()
            assertSame(cancelled, failure)
        }
    }
}
