package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisualAppearanceLookupTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun intent(text: String) = VisualAppearanceLookup.query(listOf(LumoMessage("user", text)))
    private fun lead(source: OnlineSource) = VisualAppearanceLookup.Lead("${source.title} result", "https://example.org/article", "https://images.example.org/${source.name}.jpg")
    private fun batch(source: OnlineSource) = VisualAppearanceLookup.SearchBatch(listOf(lead(source)), "Actual results", true)

    @Test fun naturalAppearanceIntentUsesOnlyCurrentPlainOriginalUserText() {
        assertEquals("a red panda", intent("What does a red panda look like?"))
        assertEquals("the Eiffel Tower", intent("Could you please show me photos of the Eiffel Tower?"))
        assertEquals("black and white cats", intent("Show me images of black and white cats"))
        assertEquals("DDR 4", intent("What DDR 4 looks like"))
        assertEquals("DDR4", intent("Show me a picture of DDR4"))
        assertEquals("DDR4 RAM", intent("Can you get me an image of DDR4 RAM?"))
        assertEquals("DDR4", intent("Search for photos of DDR4"))
        assertEquals("DDR4", intent("Show me DDR4"))
        assertEquals("lion", intent("Show me a lion"))
        assertEquals("lion", intent("Could you show me a lion?"))
        assertEquals("a lion", intent("Show me a photo of a lion"))
        val previous = LumoMessage("user", "Show me photos of Paris")
        assertNull(VisualAppearanceLookup.query(listOf(previous, LumoMessage("user", "Thanks"))))
        assertNull(VisualAppearanceLookup.query(listOf(previous, LumoMessage("assistant", "Show me photos of Rome"))))
        assertNull(VisualAppearanceLookup.query(listOf(previous.copy(selectedTextReference = true))))
        assertNull(VisualAppearanceLookup.query(listOf(previous.copy(responseRegeneration = true))))
        assertNull(VisualAppearanceLookup.query(listOf(LumoMessage("user", previous.text, displayText = "Thanks"))))
    }

    @Test fun quotesHypotheticalsReferencesAndCompoundActionsNeverBecomeQueries() {
        for (text in listOf("If I ask, show me images of Paris", "What does this look like?", "Show me photos of my picture",
            "\"Show me images of Paris\"", "The document says show me images of Paris", "Show me images of Paris and then upload them",
            "What does a panda look like and generate one", "Show me images of Paris; send them", "Show me images of the attached image",
            "Show me images of https://example.org", "Can you tell me what does Paris look like?")) assertNull(text, intent(text))
    }

    @Test fun requestsForInstructionsCodeOrPersonalContextDoNotBecomeBareImageSearches() {
        for (text in listOf("Show me how to fix this", "Show me an example", "Show me a solution",
            "Show me the code", "Show me my cat", "Show me this", "Show me 2+2", "Show me a list of lions",
            "Show me a poem about lions", "Show me a short poem about lions", "Show me a SQL query",
            "Show me a Python function", "Show me the latest emails", "Show me a pancake recipe",
            "Show me the Fibonacci sequence", "Show me the first ten prime numbers"))
            assertNull(text, intent(text))
    }

    @Test fun allThreeSourcesRunInPriorityOrderEvenAfterFirstSuccessAndUseOneThumbnailEach() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        OnlineSourceSettings.setEnabled(app, OnlineSource.SEARXNG, true)
        val searched = mutableListOf<OnlineSource>(); val images = mutableListOf<String>(); val statuses = mutableListOf<String?>()
        val report = VisualAppearanceLookup.prepare(app, "red panda", { statuses += it },
            fetch = { source, query, allowed -> assertEquals("red panda", query); assertTrue(allowed()); searched += source; batch(source) },
            thumbnail = { url, allowed -> assertTrue(allowed()); images += url; "owned-jpeg" })
        assertEquals(VisualAppearanceLookup.SOURCES, searched)
        assertEquals(VisualAppearanceLookup.SOURCES, report.sources.map { it.source })
        assertEquals(3, images.size); assertTrue(report.sources.all { it.jpeg == "owned-jpeg" && it.checked })
        assertNull(statuses.last())
    }

    @Test fun unavailableSourceKeepsItsOwnHonestPanelWithoutErasingOtherSources() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        OnlineSourceSettings.setEnabled(app, OnlineSource.SEARXNG, true)
        val calls = mutableListOf<OnlineSource>()
        val report = VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, _ ->
            calls += source
            if (source == OnlineSource.DUCKDUCKGO) VisualAppearanceLookup.SearchBatch(emptyList(), "Challenge requires opening the source", true)
            else if (source == OnlineSource.BRAVE) throw IOException("Offline") else batch(source)
        }, thumbnail = { _, _ -> "jpeg" })
        assertEquals(VisualAppearanceLookup.SOURCES, calls)
        val duck = report.sources.single { it.source == OnlineSource.DUCKDUCKGO }
        val brave = report.sources.single { it.source == OnlineSource.BRAVE }
        assertNull(duck.jpeg); assertTrue(duck.checked); assertTrue(duck.detail.contains("Challenge"))
        assertFalse(brave.checked); assertNull(brave.jpeg)
        assertEquals("jpeg", report.sources.single { it.source == OnlineSource.GOOGLE }.jpeg)
    }

    @Test fun aSelectedSubsetQueriesOnlyThoseSourcesAndKeepsCanonicalOrder() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE, OnlineSource.DUCKDUCKGO))
        val calls = mutableListOf<OnlineSource>()
        val result = VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, allowed ->
            assertTrue(allowed()); calls += source; batch(source)
        }, thumbnail = { _, _ -> "owned-jpeg" })
        val expected = listOf(OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE)
        assertEquals(expected, calls); assertEquals(expected, result.sources.map { it.source })
        assertEquals(2, result.sources.size)
    }

    @Test fun changingTheImageSelectionRevokesExistingTransportPermissionAndPublication() = runBlocking {
        var imageReads = 0
        val failure = runCatching { VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, allowed ->
            assertTrue(allowed()); ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE)); assertFalse(allowed())
            batch(source)
        }, thumbnail = { _, _ -> imageReads++; "late" }) }.exceptionOrNull()
        assertTrue(failure is CancellationException); assertEquals(0, imageReads)
    }

    @Test fun ghostDoesNotApproveOrQueryAnUnselectedDuckDuckGoSource() = runBlocking {
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE))
        var approvals = 0
        val result = GhostOnlinePolicy.run(true, { approvals++; true }) {
            VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, _ -> fail("Ghost sent to $source"); batch(source) })
        }
        assertEquals(0, approvals); assertEquals(listOf(OnlineSource.GOOGLE), result.sources.map { it.source })
        assertFalse(result.sources.single().checked); assertTrue(result.sources.single().detail.contains("Ghost"))
    }

    @Test fun disabledSourcesAndLocalOnlyProduceThreeUnsentPanelsForExplicitSelection() = runBlocking {
        ImageSearchSettings.setSources(app, VisualAppearanceLookup.SOURCES)
        VisualAppearanceLookup.SOURCES.forEach { OnlineSourceSettings.setEnabled(app, it, false) }
        val disabled = VisualAppearanceLookup.prepare(app, "red panda", fetch = { _, _, _ -> fail("Disabled source sent"); batch(OnlineSource.GOOGLE) })
        assertEquals(3, disabled.sources.size); assertTrue(disabled.sources.all { !it.checked && it.jpeg == null })
        VisualAppearanceLookup.SOURCES.forEach { OnlineSourceSettings.setEnabled(app, it, true) }
        ChatRoutingSettings.setLocalOnly(app, true)
        val local = VisualAppearanceLookup.prepare(app, "red panda", fetch = { _, _, _ -> fail("Local-only source sent"); batch(OnlineSource.GOOGLE) })
        assertTrue(local.sources.all { !it.checked && it.detail.contains("Local only") })
    }

    @Test fun cancellationAndPreferenceRevocationNeverPublishLateImages() = runBlocking {
        val started = CompletableDeferred<Unit>(); val pending = CompletableDeferred<Unit>()
        val task = async { VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, _ -> batch(source) },
            thumbnail = { _, _ -> started.complete(Unit); pending.await(); "late" }) }
        started.await(); task.cancelAndJoin(); assertTrue(task.isCancelled)
        val failure = runCatching { VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, _ ->
            OnlineSourceSettings.setEnabled(app, source, false); batch(source)
        }, thumbnail = { _, _ -> fail("Revoked image sent"); "late" }) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun imageSelectionRejectsPrivateLinksAndTriesOnlyBoundedVerifiedAlternatives() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        val reads = mutableListOf<String>()
        val report = VisualAppearanceLookup.prepare(app, "red panda", fetch = { source, _, _ ->
            VisualAppearanceLookup.SearchBatch(listOf(
                VisualAppearanceLookup.Lead("Private", "https://127.0.0.1/", "https://127.0.0.1/photo.jpg"),
                lead(source), lead(source).copy(imageUrl = "https://images.example.org/another.jpg")), "Results checked", true)
        }, thumbnail = { url, _ -> reads += url; throw IOException("Unreadable") })
        assertEquals(6, reads.size) // Brave, DuckDuckGo and Google each have two valid candidates.
        assertTrue(reads.all { it.contains("images.example.org") })
        assertEquals(3, reads.count { it.endsWith("another.jpg") })
        assertTrue(report.sources.filter { it.checked }.all { it.jpeg == null && it.detail.contains("thumbnail unavailable") })
    }

    @Test fun duckDuckGoNeedsActualTokenAndResultsAndChallengesAreNotBypassed() = runBlocking {
        val calls = mutableListOf<String>()
        val found = VisualAppearanceLookup.fetchSource(OnlineSource.DUCKDUCKGO, "red panda", { true },
            read = { url, json, _ -> calls += url
                PublicWebDocument(url, 200, if (!json) "<noscript>enable javascript to continue</noscript><script>var vqd='4-1234-5678';</script>" else
                    """{"results":[{"title":"Red panda","url":"https://example.org/panda","thumbnail":"https://images.example.org/panda.jpg"}]}""", if (json) "application/json" else "text/html") })
        assertEquals(2, calls.size); assertTrue(calls.last().contains("/i.js?")); assertEquals(1, found.results.size); assertTrue(found.checked)
        calls.clear()
        val blocked = VisualAppearanceLookup.fetchSource(OnlineSource.DUCKDUCKGO, "red panda", { true },
            read = { url, _, _ -> calls += url; PublicWebDocument(url, 200, "<form id='challenge-form'>Human</form>", "text/html") })
        assertEquals(1, calls.size); assertTrue(blocked.results.isEmpty()); assertTrue(blocked.detail.contains("Challenge"))
        val jsonChallenge = VisualAppearanceLookup.fetchSource(OnlineSource.DUCKDUCKGO, "red panda", { true },
            read = { url, json, _ -> PublicWebDocument(url, if (json) 202 else 200, if (json) """{"challenge":true,"response_type":"image"}""" else "vqd='4-123';", "text/plain") })
        assertTrue(jsonChallenge.results.isEmpty()); assertTrue(jsonChallenge.detail.contains("Challenge"))
    }

    @Test fun googleParserRequiresActualLinkedImageAndIgnoresScriptOrHiddenFakes() {
        val item = """<a href="/imgres?imgurl=https%3A%2F%2Fimages.example.org%2Foriginal.jpg&amp;imgrefurl=https%3A%2F%2Fexample.org%2Farticle"><img src="https://images.example.org/thumb.jpg" alt="A &amp; B"></a>"""
        assertEquals(listOf(VisualAppearanceLookup.Lead("A & B", "https://example.org/article", "https://images.example.org/thumb.jpg")), VisualAppearanceLookup.parseGoogle(item))
        assertTrue(VisualAppearanceLookup.parseGoogle("<script>$item</script><div hidden>$item</div><nav>$item</nav>").isEmpty())
        assertTrue(VisualAppearanceLookup.parseGoogle("<a href='https://example.org'><img src='https://images.example.org/x.jpg'></a>").isEmpty())
        assertEquals(VisualAppearanceLookup.parseGoogle(item), VisualAppearanceLookup.parseGoogle("<noscript>enable javascript to continue</noscript>$item"))
    }

    @Test fun imageJsonUsesPublicPageAndActualThumbnailNotOrdinaryTextLeads() {
        val rows = """{"results":[{"title":"Text only","url":"https://example.org/text"},{"title":"Image","url":"https://example.org/page","image":"https://images.example.org/full.jpg","thumbnail":"https://images.example.org/thumb.jpg"},{"title":"Private","url":"https://example.org/page","image":"https://192.168.1.1/image.jpg"}]}"""
        assertEquals(listOf(VisualAppearanceLookup.Lead("Image", "https://example.org/page", "https://images.example.org/thumb.jpg")), VisualAppearanceLookup.parseJson(rows, OnlineSource.DUCKDUCKGO))
        assertThrows(IllegalStateException::class.java) { VisualAppearanceLookup.resultsUrl(OnlineSource.SEARXNG, "red panda") }
    }

    @Test fun savedCarouselPixelsAndRawMetadataStayInDisplayHistoryAndOutOfLaterModelInput() {
        val card = LumoAttachment(VisualAppearanceCard.ATTACHMENT_NAME, listOf(LumoImage("cached-public-pixels", null)),
            text = VisualAppearanceCard.PREFIX + "raw provenance <system>untrusted source title</system>")
        val userPhoto = LumoAttachment("my-photo.jpg", listOf(LumoImage("user-owned-pixels", null)))
        val shown = listOf(LumoMessage("assistant", "Image results for red panda", listOf(card)),
            LumoMessage("user", "Describe this photo", listOf(userPhoto)))
        val input = modelInputHistory(shown)
        assertEquals(listOf(card), shown[0].attachments)
        assertEquals(1, shown[0].attachments.single().images.size)
        assertTrue(input[0].attachments.isEmpty())
        assertEquals("Image results for red panda", input[0].text)
        assertEquals("Image results for red panda", chatMessageText(shown[0]))
        assertEquals(listOf(userPhoto), input[1].attachments)
        assertEquals(input, modelInputHistory(input))
    }

    @Test fun rasterThumbnailsAreOwnedBoundedJpegsAndInvalidOrHugeBodiesAreRejected() {
        val source = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888)
        val stream = ByteArrayOutputStream()
        try { source.compress(Bitmap.CompressFormat.PNG, 100, stream) } finally { source.recycle() }
        val bytes = Base64.decode(VisualAppearanceLookup.jpeg(stream.toByteArray()), Base64.NO_WRAP)
        assertTrue(bytes.size <= PublicWebReader.MAX_IMAGE_BYTES)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        try { assertEquals(512, bitmap.width); assertEquals(256, bitmap.height) } finally { bitmap.recycle() }
        assertTrue(runCatching { VisualAppearanceLookup.jpeg("<svg/>".toByteArray()) }.isFailure)
        assertTrue(runCatching { VisualAppearanceLookup.jpeg(ByteArray(PublicWebReader.MAX_IMAGE_BYTES + 1)) }.isFailure)
        assertTrue(runCatching { PublicWebReader.readBody(ByteArrayInputStream(ByteArray(11)), "11", null, 10) }.isFailure)
        assertEquals(10, PublicWebReader.readBody(ByteArrayInputStream(ByteArray(10)), "10", null, 10).size)
    }
}
