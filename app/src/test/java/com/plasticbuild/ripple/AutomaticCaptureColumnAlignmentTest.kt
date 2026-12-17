package com.plasticbuild.ripple

import android.graphics.Rect
import android.graphics.RectF
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Constructed geometry, not raw physical OCR evidence. No OCR/model/clipboard/network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AutomaticCaptureColumnAlignmentTest {
    private val area get() = Rect(80, 70, 500, 400)
    private fun grid(): List<Word> = listOf(listOf("Item", "Qty", "Color"), listOf("Apple", "20", "Red"),
        listOf("Pear", "", "Green"), listOf("Plum", "30", "Blue")).flatMapIndexed { row, cells ->
        cells.mapIndexedNotNull { column, value -> value.takeIf(String::isNotEmpty)?.let {
            val left = 100f + when (column) { 0 -> 0f; 1 -> 170f; else -> 250f }
            val width = when (column) { 0 -> 80f; 1 -> if (row == 0) 60f else 20f; else -> 90f }
            Word(value, row * 3 + column, 0, value.length, RectF(left, 90f + row * 70, left + width, 130f + row * 70), .95f)
        } }
    }
    private fun read(words: List<Word>, evidence: CopyOcr.TableEvidence? = null) = CaptureTextRead(
        listOf(TextNode("accepted", CopyOcr.selectionText(words), Rect(0, 0, 800, 500), words)),
        "Fixture", "balanced", 0, 800, 500, tableEvidence = evidence)

    @Test fun centeredCountsUnderWiderHeadingKeepSpreadsheetColumns() {
        fun cell(text: String, x: Int, right: Int, row: Int) = Word(text, row, 0, text.length,
            RectF(x.toFloat(), 90f + row * 65, right.toFloat(), 111f + row * 65), .95f)
        val words = listOf(cell("Item", 100, 154, 0), cell("Count", 242, 317, 0),
            cell("Maple", 100, 177, 1), cell("12", 257, 284, 1),
            cell("Cedar", 100, 179, 2), cell("34", 263, 292, 2))
        assertEquals("Item\tCount\r\nMaple\t12\r\nCedar\t34",
            AutomaticCaptureCopy.prepareArea(read(words), area).text)
    }

    @Test fun closeHeaderAutomaticallyCopiesExactTsvWithTheRealBlankCell() {
        val words = grid()
        val result = AutomaticCaptureCopy.prepareArea(read(words), area)
        assertEquals(AutomaticCaptureCopy.AreaKind.TABLE, result.kind)
        assertEquals("Item\tQty\tColor\r\nApple\t20\tRed\r\nPear\t\tGreen\r\nPlum\t30\tBlue", result.text)
        assertFalse(result.unverifiedNumericEvidence)
        assertEquals(words, read(words).nodes.single().words)
    }

    @Test fun alignedProseStillCannotBecomeAnAutomaticTableWithoutScalarRows() {
        val words = grid().map { when (it.text) { "20" -> it.copy(text = "Low"); "30" -> it.copy(text = "High"); else -> it } }
        val result = AutomaticCaptureCopy.prepareArea(read(words), area)
        assertEquals(AutomaticCaptureCopy.AreaKind.TEXT, result.kind)
        assertEquals(CopyOcr.selectionText(words), result.text)
    }

    @Test fun rejectedDigitOrIncompleteEvidenceStillForcesAcceptedTextOnly() {
        val words = grid()
        for (evidence in listOf(
            CopyOcr.TableEvidence(emptyList(), listOf(CopyOcr.TableWord("2", Rect(278, 245, 291, 270), .39f)), true),
            CopyOcr.TableEvidence(emptyList(), emptyList(), false))) {
            val result = AutomaticCaptureCopy.prepareArea(read(words, evidence), area)
            assertEquals(AutomaticCaptureCopy.AreaKind.TEXT, result.kind)
            assertEquals(CopyOcr.selectionText(words), result.text)
            assertTrue(result.unverifiedNumericEvidence)
        }
    }

    @Test fun partiallyIntersectedWordStillPreventsStructuredCopyWithoutLosingAcceptedFallback() {
        val words = grid()
        val clipped = Rect(145, 70, 500, 400) // First-column centers are outside, boxes still intersect.
        val result = AutomaticCaptureCopy.prepareArea(read(words), clipped)
        val accepted = words.filter { it.bounds.centerX() >= clipped.left && it.bounds.centerX() < clipped.right }
        assertEquals(AutomaticCaptureCopy.AreaKind.TEXT, result.kind)
        assertEquals(CopyOcr.selectionText(accepted), result.text)
    }

    @Test fun closeWordsInsideARealCellRemainJoinedWithExactTsvValues() {
        fun word(text: String, left: Float, right: Float, row: Int) =
            Word(text, row, 0, text.length, RectF(left, 90f + row * 70, right, 130f + row * 70), .95f)
        val words = listOf(word("New", 100f, 134f, 0), word("York", 140f, 180f, 0), word("20", 350f, 375f, 0),
            word("San", 100f, 128f, 1), word("Diego", 134f, 180f, 1), word("30", 350f, 375f, 1),
            word("Los", 100f, 128f, 2), word("Angeles", 134f, 190f, 2), word("40", 350f, 375f, 2))
        val result = AutomaticCaptureCopy.prepareArea(read(words), area)
        assertEquals(AutomaticCaptureCopy.AreaKind.TABLE, result.kind)
        assertEquals("New York\t20\r\nSan Diego\t30\r\nLos Angeles\t40", result.text)
    }
}
