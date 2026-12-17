package com.plasticbuild.ripple

import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ocr.TesseractEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Only the bundled synthetic fixture is read. No gallery or online provider. */
@RunWith(AndroidJUnit4::class)
class OfflineCopyLayoutInstrumentedTest {
    @Test fun singleScanSupportsIndependentClipboardRegions() = runBlocking {
        val runner = InstrumentationRegistry.getInstrumentation()
        val bitmap = runner.context.assets.open("ripple-copy-layout.png").use { BitmapFactory.decodeStream(it) }
        try {
            val read = TesseractEngine.extractRead(runner.targetContext, bitmap)
            fun select(top: Int, bottom: Int) =
                AutomaticCaptureCopy.prepareArea(read, Rect(38, top, 700, bottom))
            assertEquals("9405 5301 0935 5616 9698 28", select(679, 759).text)
            assertEquals("Touch and hold the navigation handle to search using the content on your screen.",
                CopyClipboardProse.reflow(select(409, 559).text))
            val table = select(790, 1020)
            assertEquals("geometry=" + read.nodes.flatMap { it.words }.filter { it.bounds.centerY() in 790f..1020f }.map { it.text to it.bounds } + " table issues=" + CaptureTable.fromOcrWords(read.nodes.flatMap { it.words }
                .filter { it.bounds.centerY() in 790f..1020f }).issues + " numeric uncertainty=" +
                table.unverifiedNumericEvidence, "Item\tCount\r\nMaple\t12\r\nCedar\t34", table.text)
        } finally {
            bitmap.recycle()
        }
    }
}

