package com.plasticbuild.ripple.ocr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingGlyphsTest {
    private val five = glyph("11111", "10000", "10000", "11110", "00001", "00001", "11110")
    private val letter = glyph("01111", "10000", "10000", "01110", "00001", "00001", "11110")
    private val nine = glyph("01110", "10001", "10001", "01111", "00001", "00001", "11110")

    private fun glyph(vararg rows: String) = BooleanArray(16 * 24) { index ->
        rows[(index / 16) * 7 / 24][(index % 16) * 5 / 16] == '1'
    }

    @Test fun repeatedSameFontDigitsCorroborateFive() {
        assertTrue(TrackingGlyphs.looksLikeRepeatedFive(five, listOf(five, five.clone()), listOf(nine)))
        assertFalse(TrackingGlyphs.looksLikeRepeatedFive(five, listOf(five), listOf(nine)))
    }

    @Test fun actualLetterOrCompetingShapeIsNotReplaced() {
        assertFalse(TrackingGlyphs.looksLikeRepeatedFive(letter, listOf(five, five), listOf(nine)))
        assertFalse(TrackingGlyphs.looksLikeRepeatedFive(five, listOf(five, five), listOf(five)))
    }
}
