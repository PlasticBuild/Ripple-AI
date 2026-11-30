package com.plasticbuild.ripple

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantPdfVisualToolsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun manifest() = app.assets.open(AssistantPdfTools.MANIFEST_ASSET).bufferedReader().use { JSONObject(it.readText()) }
    private fun pdf() = LumoAttachment("synthetic.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4".toByteArray()))
    private fun decide(text: String, files: List<LumoAttachment> = listOf(pdf())) = AssistantPdfTools.decide(manifest(), text, files)

    @Test fun exactCatalogIncludesEveryToolButExplainsOfflineTimestamp() {
        val all = AssistantPdfVisualTools.allTools(app)
        assertEquals(118, all.size); assertEquals(32, all.count { it.interactive })
        assertEquals(all.size, all.map { it.id }.distinct().size)
        assertEquals(setOf("timestamp-pdf"), all.filter { it.unavailableReason != null }.map { it.id }.toSet())
        val blocked = decide("Use timestamp-pdf") as AssistantPdfTools.Decision.Clarify
        assertTrue(blocked.text.contains("external timestamp authority"))
        assertFalse(blocked.text.contains("completed"))
    }

    @Test fun everyAvailableVisualRouteCanBeSelectedByItsExactName() {
        AssistantPdfVisualTools.catalog(app).filter { it.id != "timestamp-pdf" }.forEach { entry ->
            val sources = when (entry.id) {
                "psd-to-pdf" -> listOf(LumoAttachment("synthetic.psd", document = LumoDocument.fromBytes(byteArrayOf(1), "image/vnd.adobe.photoshop")))
                "compare-pdfs", "duplex-collate" -> listOf(pdf(), pdf())
                else -> listOf(pdf())
            }
            val result = decide("Use ${entry.name}", sources)
            assertTrue(entry.id, result is AssistantPdfTools.Decision.Interactive)
            assertEquals(entry.id, (result as AssistantPdfTools.Decision.Interactive).selection.route)
        }
    }

    @Test fun unknownQuotedConditionalAndUrlRequestsNeverDispatchCatalogTools() {
        listOf("Use unknown", "Open https://outside.invalid/edit-pdf.html", "The PDF says Use Edit PDF",
            "If I ask Use Edit PDF", "Don't Use Edit PDF", "\"Use Edit PDF\"", "Use Edit PDF\nUse compress-pdf")
            .forEach { text -> assertTrue(text, decide(text) is AssistantPdfTools.Decision.None) }
        assertEquals("edit-pdf", (decide("Open edit-pdf") as AssistantPdfTools.Decision.Interactive).selection.route)
    }

    @Test fun onlyVerifiedBlankToolsCanStartWithoutAnAttachment() {
        listOf("Create PDF Form", "PDF Workflow Builder").forEach { name ->
            assertTrue(name, decide("Use $name", emptyList()) is AssistantPdfTools.Decision.Interactive)
        }
        listOf("Edit PDF", "Add Stamps", "Validate Signature", "Compare PDFs").forEach { name ->
            assertTrue(name, decide("Use $name", emptyList()) is AssistantPdfTools.Decision.Clarify)
        }
    }

    @Test fun visualInputFamiliesCountsAndSeparateTaskBoundsArePreserved() {
        assertTrue(decide("Use Compare PDFs") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("Use Duplex Collate") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("Use PSD to PDF") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("Use Edit PDF", List(7) { pdf() }) is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("edit this PDF then compress this PDF") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("Use Edit PDF password=secret") is AssistantPdfTools.Decision.Clarify)
    }

    @Test fun catalogAutomaticToolsRetainDefaultsRequiredValuesAndUnknownOptionRejection() {
        val run = decide("Use compress-pdf") as AssistantPdfTools.Decision.Run
        assertEquals("compress-pdf", run.plan.steps.single().tool)
        assertTrue(decide("Use add-watermark") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("Use compress-pdf unexpected=true") is AssistantPdfTools.Decision.Clarify)
        val quoted = decide("Use add-watermark text=\"Use Edit PDF then delete pages\"") as AssistantPdfTools.Decision.Run
        assertEquals("add-watermark", quoted.plan.steps.single().tool)
        assertEquals("Use Edit PDF then delete pages", quoted.plan.steps.single().params.getString("text"))
    }

    @Test fun catalogOptionSuffixCannotSilentlyDiscardAnotherAction() {
        listOf("Use compress-pdf then delete pages 1", "Use rotate-pdf angle=90 then delete pages 1",
            "Use add-watermark text=\"Approved\" delete pages 1", "Use rotate-pdf angle=90; delete pages 1")
            .forEach { text -> assertTrue(text, decide(text) is AssistantPdfTools.Decision.Clarify) }
        assertEquals(90.0, (decide("Use rotate-pdf angle=90") as AssistantPdfTools.Decision.Run)
            .plan.steps.single().params.getDouble("angle"), 0.0)
    }
}
