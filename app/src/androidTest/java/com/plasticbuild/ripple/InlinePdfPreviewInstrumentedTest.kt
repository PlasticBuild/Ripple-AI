package com.plasticbuild.ripple

import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfDocument
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class InlinePdfPreviewInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun original(): LumoPdf {
        val bytes = ByteArrayOutputStream()
        val document = PdfDocument()
        try {
            for (index in 0..1) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(200, 100, index + 1).create())
                page.canvas.drawColor(if (index == 0) AndroidColor.RED else AndroidColor.BLUE)
                document.finishPage(page)
            }
            document.writeTo(bytes)
        } finally { document.close() }
        return LumoPdf.fromBytes(bytes.toByteArray())
    }
    private fun privatePreviewEntries(): Set<String> = context.cacheDir.listFiles().orEmpty()
        .filter { it.name.startsWith("ripple-pdf-preview-") }.map { it.name }.toSet()

    @Test fun nativeRenderingUsesExactPagesWithoutLeavingNamedDocumentBytes() = runBlocking {
        val pdf = original(); val before = pdf.bytes; val cached = privatePreviewEntries()
        for ((index, color) in listOf(0 to AndroidColor.RED, 1 to AndroidColor.BLUE)) {
            val page = withContext(Dispatchers.IO) { InlinePdfPreviewFiles.render(context, pdf, index, 600) }
            try {
                assertEquals(index, page.index); assertEquals(2, page.count)
                assertEquals(600, page.frame.width); assertEquals(300, page.frame.height)
                assertEquals(color, page.frame.getPixel(300, 150))
            } finally { page.frame.recycle() }
        }
        assertArrayEquals(before, pdf.bytes)
        assertEquals(cached, privatePreviewEntries())
    }

    @Test fun closingGhostOwnerRetiresItsVisiblePreviewWithoutAProviderOrNewTurn() {
        val pdf = original()
        val owner = LumoConversation(context, null, null, homeChat = true, provider = ChatProvider.LOCAL, ghost = true,
            completion = ChatCompletionBackend { _, _, _, _, _ -> error("No provider call is allowed.") })
        try {
            compose.runOnIdle { owner.messages.add(LumoMessage("assistant", "Fixture", listOf(LumoAttachment("private.pdf", pdf = pdf)))) }
            compose.setContent { MaterialTheme {
                LocalPdfAttachmentCard(LumoAttachment("private.pdf", pdf = pdf), MaterialTheme.colorScheme.onSurface, owner)
            } }
            compose.onNodeWithTag("local-pdf-open").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("local-pdf-preview-page").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { assertEquals(1, owner.messages.size); owner.close() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("local-pdf-preview").fetchSemanticsNodes().isEmpty() }
            assertTrue(privatePreviewEntries().isEmpty())
        } finally { compose.runOnIdle { owner.close() } }
    }

    @Test fun previewFitsMeasuredCardWidthAndKeepsPageNavigationAndClose() {
        val pdf = original(); val before = pdf.bytes; val cached = privatePreviewEntries()
        val width = mutableIntStateOf(300)
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    Box(Modifier.width(width.intValue.dp)) {
                        if (visible.value) InlinePdfPreview(pdf, "fixture.pdf", MaterialTheme.colorScheme.onSurface,
                            owner = null, onClose = { visible.value = false })
                    }
                }
            }
        }
        fun waitForPage() = compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("local-pdf-preview-page").fetchSemanticsNodes().isNotEmpty()
        }
        waitForPage()
        compose.onNodeWithTag("local-pdf-preview-previous").assertIsNotEnabled()
        var page = compose.onNodeWithTag("local-pdf-preview-page").fetchSemanticsNode().boundsInRoot
        assertEquals(300f, page.width, 1f); assertEquals(150f, page.height, 1f)
        compose.runOnIdle { width.intValue = 240 }
        waitForPage()
        page = compose.onNodeWithTag("local-pdf-preview-page").fetchSemanticsNode().boundsInRoot
        assertEquals(240f, page.width, 1f); assertEquals(120f, page.height, 1f)
        compose.onNodeWithTag("local-pdf-preview-next").performClick()
        waitForPage()
        compose.onNodeWithText("Page 2 of 2").assertIsDisplayed()
        compose.onNodeWithTag("local-pdf-preview-next").assertIsNotEnabled()
        val rendered = compose.onNodeWithTag("local-pdf-preview-page").captureToImage().asAndroidBitmap()
        assertEquals(AndroidColor.BLUE, rendered.getPixel(rendered.width / 2, rendered.height / 2))
        compose.onNodeWithTag("local-pdf-preview-previous").performClick()
        waitForPage()
        compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
        compose.onNodeWithTag("local-pdf-preview-close").performClick()
        compose.onNodeWithTag("local-pdf-preview").assertDoesNotExist()
        assertArrayEquals(before, pdf.bytes)
        assertEquals(cached, privatePreviewEntries())
    }
}
