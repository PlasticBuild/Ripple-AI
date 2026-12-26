package com.plasticbuild.ripple

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class SnapshotTranslationTest {
    private fun row(text: String, top: Int = 0, prior: String? = null) =
        SnapshotAnalysisBlock(text, 10, top, 220, top + 20, prior)

    @Test fun emptyAndNonLinguisticRowsDoNotOpenTheDetectorOrReadInstalledPacks() {
        val rows = listOf(row("📦 1234 5678 9012 3456 7890 00"), row("AB-12345", 25),
            row("https://example.org/id?x=12", 50), row("support@example.org", 75))
        for (input in listOf(emptyList(), rows)) {
            val result = SnapshotTranslation.run(input, { error("detector") }, { error("packs") },
                { _, _ -> error("translator") })
            assertEquals("complete", result.status)
            assertEquals(input.map { it.copy(translatedText = it.text) }, result.blocks)
            assertTrue(result.notes.isEmpty())
        }
    }

    @Test fun repeatedLabelsDoNotReuseOtherTrackingNumbersAndPreservePositions() {
        val input = listOf(row("Envío:\t00012345"), row("Envío:\t00456789", 25), row("Envío:\t00012345", 50))
        var identifications = 0
        var queries = 0
        var translations = 0
        val result = SnapshotTranslation.run(input,
            { identifications++; assertEquals("Envío:", it); "es" },
            { queries++; setOf("es") },
            { tag, selection ->
                translations++
                assertEquals("es", tag)
                selection.translated { part -> assertEquals("Envío:", part); "Shipment:" }
            })
        assertEquals(1, identifications)
        assertEquals(1, queries)
        assertEquals(2, translations)
        assertEquals("complete", result.status)
        assertEquals(input.map { it.copy(translatedText = it.text.replace("Envío", "Shipment"), sourceLanguage = "es") }, result.blocks)
    }

    @Test fun targetLanguageAndAmbiguousRowsNeedNoPackInventory() {
        val input = listOf(row("Hello"), row("xx", prior = "Existing"))
        val result = SnapshotTranslation.run(input, { if (it == "Hello") "en" else null },
            { error("packs") }, { _, _ -> error("translator") })
        assertEquals("unavailable", result.status)
        assertEquals("Hello", result.blocks[0].translatedText)
        assertEquals("Existing", result.blocks[1].translatedText)
        assertEquals("und", result.blocks[1].sourceLanguage)
    }

    @Test fun onlyInstalledLanguagesRunAndOneMissingPackDoesNotLoseOtherAnswers() {
        val input = listOf(row("Hola"), row("Guten Tag"), row("Danke"), row("Hola"))
        val result = SnapshotTranslation.run(input, { if (it == "Hola") "es" else "de" }, { setOf("es") },
            { source, _ -> assertEquals("es", source); "Hello" })
        assertEquals("unavailable", result.status)
        assertEquals(listOf("Hello", null, null, "Hello"), result.blocks.map { it.translatedText })
        assertTrue(result.notes.single().contains("packs: de."))
    }

    @Test fun inventoryFailureIsReadOnlyOnceAndDoesNotSuggestUnneededDownloads() {
        var inventories = 0
        val result = SnapshotTranslation.run(List(60) { row("Hola $it") }, { "es" },
            { inventories++; throw IOException("query failed") }, { _, _ -> error("translator") })
        assertEquals("failed", result.status)
        assertEquals(1, inventories)
        assertFalse(result.notes.any { it.contains("Missing") })
    }

    @Test fun timedOutWorkDoesNotQueueMoreSdkTasksOrOverwriteACompletedAnswer() {
        var calls = 0
        val input = listOf(row("Hola", prior = "Hello"), row("Adiós", prior = "Goodbye"))
        val result = SnapshotTranslation.run(input, { "es" }, { setOf("es") },
            { _, _ -> calls++; throw TimeoutException() })
        assertEquals(input, result.blocks)
        assertEquals(1, calls)
        assertEquals("failed", result.status)
        assertTrue(result.notes.single().contains("timed out"))
    }

    @Test fun abortsAreNotReclassifiedAsTranslationFailures() {
        assertThrows(CancellationException::class.java) {
            SnapshotTranslation.run(listOf(row("Hola")), { "es" }, { throw CancellationException() },
                { _, _ -> error("translator") })
        }
        assertThrows(InterruptedException::class.java) {
            SnapshotTranslation.run(listOf(row("Hola")), { "es" }, { setOf("es") },
                { _, _ -> throw InterruptedException() })
        }
    }

    @Test fun blankAndOversizedAnswersCannotTruncateAnIdentifierOrEraseAPriorSuccess() {
        val input = listOf(row("Envío:12345678", prior = "Shipment:12345678"))
        for (answer in listOf("   ", "x".repeat(31999) + "📦12345678")) {
            val result = SnapshotTranslation.run(input, { "es" }, { setOf("es") }, { _, _ -> answer })
            assertEquals("failed", result.status)
            assertEquals(input, result.blocks)
        }
    }
}
