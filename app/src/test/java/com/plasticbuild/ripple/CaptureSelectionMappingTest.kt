package com.plasticbuild.ripple

import android.graphics.RectF
import com.plasticbuild.ripple.ui.components.Word
import com.plasticbuild.ripple.ui.components.selectedCaptureWords
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CaptureSelectionMappingTest {
    @Test fun repeatedWordsRetainSourceGeometryAndReadingOrderAfterZoom() {
        val source = List(3) { i -> Word("yes", 0, 0, 3, RectF(i * 30f, 1f, i * 30f + 25f, 21f)) }
        val display = source.mapIndexed { index, word -> word.copy(index = index, bounds = RectF(3f, 3f, 6f, 6f)) }
        val selected = selectedCaptureWords(listOf(display[2], display[0]), display, source)!!
        assertEquals(listOf(source[2], source[0]), selected)
        assertNotSame(source[2].bounds, selected.first().bounds)
        assertEquals(0, selected.first().index)
    }

    @Test fun staleDisplayWordRejectsTheEntireSelection() {
        val display = List(2) { i -> Word("same", i, 0, 4, RectF(1f, 1f, 3f, 3f)) }
        assertNull(selectedCaptureWords(listOf(display[0], display[1].copy()), display, display))
        assertNull(selectedCaptureWords(display, display, display.take(1)))
        assertTrue(selectedCaptureWords(emptyList(), display, display)!!.isEmpty())
    }

    @Test fun selectingALargePageUsesOneDisplayLookupPerWord() {
        val source = List(4000) { i -> Word("token", i, 0, 5, RectF()) }
        var reads = 0
        val display = object : AbstractList<Word>() {
            override val size = source.size
            override fun get(index: Int): Word { reads++; return source[index] }
        }
        val result = selectedCaptureWords(source.asReversed(), display, source)!!
        assertEquals(source.size, reads)
        assertEquals(source.lastIndex, result.first().index)
    }
}
