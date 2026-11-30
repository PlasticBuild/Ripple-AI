package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisualAppearanceCardTest {
    private fun jpeg(width: Int = 8, height: Int = 6): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        try { return ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out); Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) } }
        finally { bitmap.recycle() }
    }
    private fun url(source: OnlineSource) = when (source) {
        OnlineSource.BRAVE -> "https://search.brave.com/images?q=silver+fox"
        OnlineSource.DUCKDUCKGO -> "https://duckduckgo.com/?q=silver+fox&iax=images&ia=images"
        OnlineSource.SEARXNG -> "http://127.0.0.1:8888/search?q=silver+fox&categories=images&format=json"
        else -> "https://www.google.com/search?q=silver+fox&tbm=isch&num=6"
    }
    private fun report(encoded: String? = jpeg()) = VisualAppearanceLookup.Report("silver fox", VisualAppearanceCard.SOURCES.map { source ->
        VisualAppearanceLookup.SourceResult(source, url(source), "Silver fox photograph",
            "https://photos.example.com/fox", "https://photos.example.com/fox.jpg", encoded, "", true)
    })
    private fun mutate(attachment: LumoAttachment, change: (JSONObject) -> Unit): LumoAttachment {
        val value = JSONObject(attachment.text!!.removePrefix(VisualAppearanceCard.PREFIX))
        change(value)
        return attachment.copy(text = VisualAppearanceCard.PREFIX + value)
    }

    @Test fun cachedPixelsAndFourSourceProvenanceSurviveSavedPreviewRemoval() = runBlocking {
        val attachment = VisualAppearanceCard.attachment(report())
        try {
            assertEquals(4, attachment.images.size)
            assertTrue(attachment.images.all { it.preview != null && it.preview!!.width == 8 })
            val card = VisualAppearanceCard.read(attachment)!!
            assertEquals(VisualAppearanceCard.SOURCES, card.panels.map { it.source })
            assertEquals(listOf(0, 1, 2, 3), card.panels.map { it.imageIndex })
            assertEquals("Brave Images", card.panels[1].label)
            assertEquals("Google Images", card.panels[3].label)
            val saved = attachment.copy(images = attachment.images.map { it.copy(preview = null) })
            assertEquals(card, VisualAppearanceCard.read(saved))
            assertTrue(saved.images.all { it.preview == null })
        } finally { attachment.discard() }
    }
    @Test fun unavailableSourceKeepsItsOwnSlotWithoutBorrowingAnotherPhoto() = runBlocking {
        val original = report()
        val sources = original.sources.map { if (it.source == OnlineSource.SEARXNG) it.copy(jpeg = null, checked = false, detail = "SearXNG is disabled.") else it }
        val attachment = VisualAppearanceCard.attachment(original.copy(sources = sources))
        try {
            assertEquals(3, attachment.images.size)
            val card = VisualAppearanceCard.read(attachment)!!
            assertEquals(VisualAppearanceCard.SOURCES, card.panels.map { it.source })
            val unavailable = card.panels.single { it.source == OnlineSource.SEARXNG }
            assertFalse(unavailable.ready); assertFalse(unavailable.checked)
            assertEquals("SearXNG is disabled.", unavailable.detail)
            val ready = card.panels.filter { it.source != OnlineSource.SEARXNG }
            assertTrue(ready.all { it.ready && it.checked })
            assertEquals(listOf(0, 1, 2), ready.map { it.imageIndex })
        } finally { attachment.discard() }
    }
    @Test fun everyNonemptyCanonicalSubsetKeepsOnlyItsOwnPhotosAndProvenance() = runBlocking {
        val original = report()
        for (mask in 1 until (1 shl original.sources.size)) {
            val subset = original.sources.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            val attachment = VisualAppearanceCard.attachment(original.copy(sources = subset))
            try {
                val card = VisualAppearanceCard.read(attachment)!!
                assertEquals(subset.map { it.source }, card.panels.map { it.source })
                assertEquals(subset.size, attachment.images.size)
                assertEquals(subset.indices.toList(), card.panels.map { it.imageIndex })
            } finally { attachment.discard() }
        }
    }
    @Test fun emptyRepeatedUnsupportedOrOversizedSourceSubsetsAreRejected() = runBlocking {
        val original = report(encoded = null)
        val invalid = listOf(emptyList(), listOf(original.sources[0], original.sources[0]), original.sources + original.sources.first(),
            listOf(original.sources[0].copy(source = OnlineSource.BRAVE_AI)))
        for (sources in invalid) assertTrue(runCatching { VisualAppearanceCard.attachment(original.copy(sources = sources)) }.exceptionOrNull() is IOException)
        val attachment = VisualAppearanceCard.attachment(original.copy(sources = original.sources.take(2)))
        try {
            assertNull(VisualAppearanceCard.read(mutate(attachment) { it.getJSONArray("panels").getJSONObject(1).put("source", "SEARXNG") }))
            assertNull(VisualAppearanceCard.read(mutate(attachment) { it.getJSONArray("panels").getJSONObject(1).put("source", "BRAVE_AI") }))
            assertNull(VisualAppearanceCard.read(mutate(attachment) { it.put("panels", org.json.JSONArray()) }))
        } finally { attachment.discard() }
    }
    @Test fun sourceUrlChecksRejectCrossSourceLinksAndNonPublicAttribution() = runBlocking {
        val attachment = VisualAppearanceCard.attachment(report())
        try {
            for (bad in listOf("javascript:alert(1)", "file:///private/photo.jpg", "https://127.0.0.1/photo", "https://user:secret@example.com/photo", "https://localhost/photo", "https://0x7f000001/photo", "https://printer.home/photo", "https://printer/photo", "https://example.com:8443/photo", "https://198.18.0.1/photo", "https://192.0.2.1/photo")) {
                assertFalse(bad, VisualAppearanceCard.safePublicUrl(bad))
                assertNull(VisualAppearanceCard.read(mutate(attachment) { it.getJSONArray("panels").getJSONObject(0).put("pageUrl", bad) }))
            }
            assertNull(VisualAppearanceCard.read(mutate(attachment) { it.getJSONArray("panels").getJSONObject(0)
                .put("resultsUrl", "https://duckduckgo.com.evil.example/?q=fox&ia=images") }))
            assertTrue(VisualAppearanceCard.safeResultsUrl(OnlineSource.SEARXNG, url(OnlineSource.SEARXNG)))
            assertTrue(VisualAppearanceCard.safeResultsUrl(OnlineSource.SEARXNG, "https://search.example.com/prefix/search?q=fox&categories=images"))
            assertTrue(VisualAppearanceCard.safeResultsUrl(OnlineSource.SEARXNG, "https://search.example.com:8888/prefix/search?q=fox&categories=images"))
            assertFalse(VisualAppearanceCard.safeResultsUrl(OnlineSource.SEARXNG, "http://search.example.com/search?q=fox&categories=images"))
        } finally { attachment.discard() }
    }
    @Test fun malformedIndexOrderTypesAndUnboundedMetadataAreRejected() = runBlocking {
        val attachment = VisualAppearanceCard.attachment(report())
        try {
            val changes: List<(JSONObject) -> Unit> = listOf(
                { it.put("version", 2) }, { it.put("query", "a".repeat(241)) }, { it.put("unexpected", true) },
                { it.getJSONArray("panels").getJSONObject(0).put("source", "GOOGLE") },
                { it.getJSONArray("panels").getJSONObject(0).put("imageIndex", 4) },
                { it.getJSONArray("panels").getJSONObject(1).put("imageIndex", 0) },
                { it.getJSONArray("panels").getJSONObject(0).put("checked", "true") },
                { it.getJSONArray("panels").getJSONObject(0).put("imageIndex", 0.5) },
            )
            changes.forEach { assertNull(VisualAppearanceCard.read(mutate(attachment, it))) }
            assertNull(VisualAppearanceCard.read(attachment.copy(text = attachment.text + " ".repeat(VisualAppearanceCard.MAX_METADATA))))
            assertNull(VisualAppearanceCard.read(attachment.copy(name = "ordinary photo")))
            assertNull(VisualAppearanceCard.read(attachment.copy(images = attachment.images.take(2))))
            assertNull(VisualAppearanceCard.read(attachment.copy(images = attachment.images + attachment.images.first())))
            assertNull(VisualAppearanceCard.read(mutate(attachment) { root ->
                val panels = root.getJSONArray("panels"); panels.put(panels.getJSONObject(0))
            }))
        } finally { attachment.discard() }
    }
    @Test fun corruptOrOversizedDownloadedPreviewBecomesHonestUnavailablePanel() = runBlocking {
        for (encoded in listOf("not-a-jpeg", jpeg(513, 1), jpeg() + " ")) {
            val attachment = VisualAppearanceCard.attachment(report(encoded))
            try {
                val card = VisualAppearanceCard.read(attachment)!!
                assertTrue(attachment.images.isEmpty())
                assertTrue(card.panels.all { !it.ready && it.detail.contains("could not be verified") })
            } finally { attachment.discard() }
        }
        val reversed = report().sources.reversed()
        val reordered = VisualAppearanceCard.attachment(VisualAppearanceLookup.Report("silver fox", reversed))
        try { assertEquals(reversed.map { it.source }, VisualAppearanceCard.read(reordered)!!.panels.map { it.source }) }
        finally { reordered.discard() }
    }
    @Test fun aPreviewNeedsAReceivedSourceResponseAndVerifiedProvenance() = runBlocking {
        val original = report()
        val unchecked = original.copy(sources = original.sources.map { it.copy(checked = false) })
        val attachment = VisualAppearanceCard.attachment(unchecked)
        try { assertTrue(attachment.images.isEmpty()); assertTrue(VisualAppearanceCard.read(attachment)!!.panels.all { !it.ready && !it.checked }) }
        finally { attachment.discard() }
        val invalid = VisualAppearanceCard.attachment(original.copy(sources = original.sources.map { it.copy(imageUrl = "http://example.com/fox.jpg") }))
        try { assertTrue(invalid.images.isEmpty()); assertTrue(VisualAppearanceCard.read(invalid)!!.panels.all { !it.ready }) }
        finally { invalid.discard() }
    }
    private fun searxReport(): VisualAppearanceLookup.Report {
        val endpoint = "https://search.example.org/ripple"
        val results = SearxngSearch.resultsUrl(SearxngSettings.Snapshot(endpoint = endpoint), "silver fox", SearxngSearch.Category.IMAGES)
        return VisualAppearanceLookup.Report("silver fox", listOf(VisualAppearanceLookup.SourceResult(
            OnlineSource.SEARXNG, results, "Silver fox", "https://photos.example.org/fox", "https://photos.example.org/fox.jpg",
            jpeg(), checked = true, searchEndpoint = endpoint)))
    }
    @Test fun newSearxngCardKeepsExactPublicEndpointQueryAndRealPixels() = runBlocking {
        val card = VisualAppearanceCard.attachment(searxReport())
        try {
            val metadata = JSONObject(card.text!!.removePrefix(VisualAppearanceCard.PREFIX))
            assertEquals(2, metadata.getInt("version"))
            val panel = VisualAppearanceCard.read(card)!!.panels.single()
            assertTrue(panel.ready); assertEquals("https://photos.example.org/fox", panel.pageUrl)
            assertEquals(searxReport().sources.single().resultsUrl, panel.resultsUrl)
            assertEquals(1, card.images.size)
        } finally { card.discard() }
    }
    @Test fun legacySearxngPixelsCannotRegainAnyClickableLink() = runBlocking {
        val card = VisualAppearanceCard.attachment(report())
        try {
            val panel = VisualAppearanceCard.read(card)!!.panels.single { it.source == OnlineSource.SEARXNG }
            assertTrue(panel.ready); assertNull(panel.resultsUrl); assertNull(panel.pageUrl); assertNull(panel.imageUrl)
        } finally { card.discard() }
    }
    @Test fun newSearxngMetadataRejectsEndpointQueryAndVersionSubstitution() = runBlocking {
        val card = VisualAppearanceCard.attachment(searxReport())
        try {
            for (bad in listOf("http://127.0.0.1:8888", "https://other.example.org/ripple", "https://search.example.org/ripple?token=x", "https://search.example.org:8443/ripple"))
                assertNull(bad, VisualAppearanceCard.read(mutate(card) { it.getJSONArray("panels").getJSONObject(0).put("searchEndpoint", bad) }))
            assertNull(VisualAppearanceCard.read(mutate(card) { it.put("query", "unrelated lion") }))
            assertNull(VisualAppearanceCard.read(mutate(card) { it.put("version", 1) }))
            assertNull(VisualAppearanceCard.read(mutate(card) { it.getJSONArray("panels").getJSONObject(0).remove("searchEndpoint") }))
            assertNull(VisualAppearanceCard.read(mutate(card) { it.getJSONArray("panels").getJSONObject(0).put("resultsUrl", searxReport().sources.single().resultsUrl + "&q=other") }))
        } finally { card.discard() }
    }
}
