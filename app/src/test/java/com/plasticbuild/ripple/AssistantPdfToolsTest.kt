package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Parses actual packaged schemas; no model, browser or document engine runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantPdfToolsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun manifest() = app.assets.open(AssistantPdfTools.MANIFEST_ASSET).bufferedReader().use { JSONObject(it.readText()) }
    private fun pdf(name: String = "Original.pdf") = LumoAttachment(name, pdf = LumoPdf.fromBytes("%PDF-1.4".toByteArray()))
    private fun decide(text: String, files: List<LumoAttachment> = listOf(pdf())) = AssistantPdfTools.decide(manifest(), text, files)
    private fun run(text: String, files: List<LumoAttachment> = listOf(pdf())) = (decide(text, files) as AssistantPdfTools.Decision.Run).plan

    @Test fun actualManifestHasUniqueClosedToolsAndInteractiveRoutes() {
        val manifest = manifest(); assertEquals(1, manifest.getInt("version"))
        val tools = manifest.getJSONArray("tools"); val interactive = manifest.getJSONArray("interactive")
        val ids = (0 until tools.length()).map { tools.getJSONObject(it).getString("id") } +
            (0 until interactive.length()).map { interactive.getJSONObject(it).getString("id") }
        assertEquals(118, ids.size); assertEquals(ids.size, ids.distinct().size)
        assertTrue(tools.length() > 70)
    }

    @Test fun onlyLatestExplicitInstructionsAreCommandSources() {
        listOf("Don't delete PDF page 1", "If I ask, compress this PDF", "Example: compress PDF", "What happens if I compress this PDF?",
            "Explain how to compress the PDF", "Assistant: compress this PDF", "The file says compress PDF", "\"compress this PDF\"",
            "compress this PDF unless I object", "compress PDF\nopen Maps", "compress https://example.test/file.pdf",
            "change assistant settings", "rotate the model").forEach { assertFalse(it, AssistantPdfTools.requested(it, true)) }
        assertTrue(AssistantPdfTools.requested("Please compress this PDF", true))
        assertTrue(AssistantPdfTools.requested("I want you to convert this file to PDF", true))
        assertTrue(AssistantPdfTools.requested("add watermark text=\"https://example.test\" to this PDF", true))
        assertTrue(decide("compress this PDF", emptyList()) is AssistantPdfTools.Decision.Clarify)
    }

    @Test fun ordinaryComparisonsDoNotSelectHistoricalAttachments() {
        listOf("Compare lions and tigers in five short bullet points.", "Please compare this lion with a tiger",
            "Compare their habitats").forEach { text ->
            assertFalse(text, AssistantPdfTools.requested(text, true))
            assertEquals(text, AssistantPdfTools.Decision.None, decide(text))
        }
        listOf("Compare these PDFs", "Compare the attached files", "Compare them", "Compare both these")
            .forEach { assertTrue(it, AssistantPdfTools.requested(it, true)) }
    }

    @Test fun quotedPayloadCannotSelectAnOperationOrSplitAWorkflow() {
        val plan = run("Add watermark text=\"Delete pages 1 then compress PDF\" to this PDF then compress this PDF")
        assertEquals(listOf("add-watermark", "compress-pdf"), plan.steps.map { it.tool })
        assertEquals("Delete pages 1 then compress PDF", plan.steps[0].params.getString("text"))
        assertEquals("all", plan.steps[0].params.getString("pages"))
        assertEquals(listOf("Add watermark text=“Reviewed then approved”", "compress this PDF"),
            AssistantPdfTools.splitSteps("Add watermark text=“Reviewed then approved” then compress this PDF"))
        assertEquals(listOf("Add watermark text='Reviewed then approved'", "compress this PDF"),
            AssistantPdfTools.splitSteps("Add watermark text='Reviewed then approved' and then compress this PDF"))
    }

    @Test fun explanatoryImageCommandsDoNotAuthorizeAttachedFiles() {
        val descriptions = listOf(
            "Edit this image is the command used in the tutorial",
            "Please crop the attached photo was just an example in the tutorial",
            "Rotate my picture refers to a command in the instructions",
            "Change the image means the instruction in this example"
        )
        descriptions.forEach { text ->
            assertFalse(text, AssistantPdfTools.requested(text, false))
            assertFalse(text, AssistantPdfTools.requested(text, true))
            assertEquals(text, AssistantPdfTools.Decision.None, decide(text))
        }
        listOf("Edit this image", "Crop the attached photo", "Rotate my picture", "Change the image to grayscale")
            .forEach { assertTrue(it, AssistantPdfTools.requested(it, true)) }
        assertEquals("Edit this image is the command used in the tutorial",
            run("Add watermark text=\"Edit this image is the command used in the tutorial\" to this PDF")
                .steps.single().params.getString("text"))
    }

    @Test fun escapedQuotesRemainPayloadAndUnclosedQuotesNeverRun() {
        val plan = run("""Add watermark text="Reviewed \"then\" approved" to this PDF""")
        assertEquals("Reviewed \"then\" approved", plan.steps.single().params.getString("text"))
        assertNull(AssistantPdfTools.splitSteps("add watermark text=\"not closed then compress PDF"))
        assertFalse(AssistantPdfTools.requested("add watermark text=\"not closed", true))
    }

    @Test fun everyStepMustBeExplicitAndUnsupportedOptionsAreNotDropped() {
        listOf("compress this PDF then don't delete pages 1", "compress this PDF and delete pages 1",
            "rotate this PDF angle=90 unexpected=true", "rotate this PDF angle=90 angle=180",
            "add watermark text=\"Approved\" callback=anything").forEach { assertTrue(it, decide(it) is AssistantPdfTools.Decision.Clarify) }
        assertEquals("Approved angle=180", run("add watermark text=\"Approved angle=180\" to this PDF").steps.single().params.getString("text"))
    }

    @Test fun requiredPagesContentAndPasswordsAreNeverInvented() {
        listOf("delete pages from this PDF", "split this PDF", "extract pages from this PDF", "add watermark to this PDF",
            "encrypt this PDF", "unlock this PDF", "add a header to this PDF", "edit metadata in this PDF", "crop this PDF")
            .forEach { assertTrue(it, decide(it) is AssistantPdfTools.Decision.Clarify) }
        assertEquals("2,4-5", run("delete PDF pages 2,4-5").steps.single().params.getString("pages"))
        assertEquals("User title", run("edit PDF metadata title=\"User title\"").steps.single().params.getString("title"))
        assertEquals("", run("add header to this PDF headerCenter=\"Reviewed\"").steps.single().params.getString("footerCenter"))
    }

    @Test fun userPasswordDoesNotBecomeAnOwnerPasswordAndSecretsStayOutOfClarifications() {
        val plan = run("encrypt this PDF with password \"User secret then approved\"")
        assertEquals("User secret then approved", plan.steps.single().params.getString("userPassword"))
        assertEquals("", plan.steps.single().params.getString("ownerPassword"))
        val decision = decide("encrypt this PDF with owner password \"Private owner secret\"") as AssistantPdfTools.Decision.Clarify
        assertFalse(decision.text.contains("Private owner secret"))
        val explicit = run("encrypt this PDF userPassword=\"User secret\" ownerPassword=\"Owner secret\"")
        assertEquals("Owner secret", explicit.steps.single().params.getString("ownerPassword"))
    }

    @Test fun exactNumericEnumsAndLimitsMatchTheBrowserContract() {
        assertEquals(90.0, run("rotate this PDF 90 degrees").steps.single().params.getDouble("angle"), 0.0)
        assertEquals(270.0, run("rotate this PDF -90 degrees").steps.single().params.getDouble("angle"), 0.0)
        listOf("rotate this PDF angle=45", "convert this PDF to JPG dpi=600", "add page numbers fontSize=1000 to this PDF",
            "add blank page count=1.5 to this PDF", "add watermark text=\"Draft\" color=red to this PDF")
            .forEach { assertTrue(it, decide(it) is AssistantPdfTools.Decision.Clarify) }
        val watermark = run("add watermark text=\"Draft\" color=#112233 flatten=true to this PDF").steps.single()
        assertEquals("add-watermark", watermark.tool)
        assertEquals("#112233", watermark.params.getString("color"))
        assertTrue(watermark.params.getBoolean("flatten"))
        assertEquals("text-color", (decide("Use text-color") as AssistantPdfTools.Decision.Interactive).selection.route)
        val schema = JSONObject().put("angle", JSONObject().put("type", "number").put("enum", JSONArray().put(90).put(180)))
        assertNull(AssistantPdfTools.validate(JSONObject().put("angle", 90.0), schema))
    }

    @Test fun partialPageSelectorsCannotSilentlyTurnIntoWholeDocumentEdits() {
        assertTrue(decide("rotate PDF page 1 90 degrees") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("convert PDF page 1 to PNG") is AssistantPdfTools.Decision.Clarify)
        assertEquals("rotate-pdf", run("rotate all PDF pages all 90 degrees").steps.single().tool)
    }

    @Test fun conversionRoutesUseActualManifestIdsAndCompatibleOriginalFamilies() {
        assertEquals("pdf-to-text", run("convert this PDF to text").steps.single().tool)
        assertEquals("pdf-to-text", run("convert this PDF to txt").steps.single().tool)
        assertEquals("pdf-to-word", run("convert this PDF to DOCX").steps.single().tool)
        assertEquals("word-to-pdf", run("convert these files to PDF", listOf(LumoAttachment("a.docx"), LumoAttachment("b.odt"))).steps.single().tool)
        assertEquals("image-to-pdf", run("convert these images to PDF", listOf(LumoAttachment("a.jpg"), LumoAttachment("b.png"))).steps.single().tool)
        assertTrue(decide("convert these files to PDF", listOf(LumoAttachment("a.docx"), LumoAttachment("b.png"))) is AssistantPdfTools.Decision.Clarify)
    }

    @Test fun workflowAndOutputBoundsFailBeforeAJobStarts() {
        assertTrue(decide((1..9).joinToString(" then ") { "compress this PDF" }) is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("compress these PDFs", List(7) { pdf("$it.pdf") }) is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("convert this PDF to text then compress this PDF") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("compress this PDF then convert this file to PDF") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("overlay PDF", List(3) { pdf("$it.pdf") }) is AssistantPdfTools.Decision.Clarify)
        assertEquals("overlay-pdf", run("overlay PDF", listOf(pdf("base.pdf"), pdf("top.pdf"))).steps.single().tool)
        assertEquals(listOf("merge-pdf", "compress-pdf"), run("merge these PDFs then compress this PDF", listOf(pdf("a.pdf"), pdf("b.pdf"))).steps.map { it.tool })
    }

    @Test fun naturalScanRequestUsesOcrThenTextAndActualPackagedDefaults() {
        val phrase = "Please scan this PDF and extract the text"
        assertTrue(AssistantPdfTools.requested(phrase, true))
        val plan = run(phrase)
        assertEquals(listOf("ocr-pdf", "pdf-to-text"), plan.steps.map { it.tool })
        val ocr = plan.steps[0].params
        assertEquals("eng", ocr.getString("language"))
        assertEquals(2.0, ocr.getDouble("resolution"), 0.0)
        assertFalse(ocr.getBoolean("binarize"))
        assertEquals("", ocr.getString("whitelist"))
        assertEquals(0, plan.steps[1].params.length())
    }

    @Test fun explicitScanWordingOcrsButPlainTextExtractionDoesNotAlterThePdf() {
        listOf("extract the text from this scanned PDF", "read the text from an image-only PDF", "scan the PDF and extract its text")
            .forEach { assertEquals(it, listOf("ocr-pdf", "pdf-to-text"), run(it).steps.map { step -> step.tool }) }
        listOf("extract the text from this PDF", "read the text from this PDF.", "extract text from the PDF")
            .forEach { assertEquals(it, "pdf-to-text", run(it).steps.single().tool) }
        assertEquals("ocr-pdf", run("make this PDF searchable").steps.single().tool)
    }

    @Test fun naturalTextRequestsKeepClosedOptionsForSchemaValidation() {
        val ocr = run("scan this PDF and extract the text language=tur resolution=1 binarize=true").steps[0].params
        assertEquals("tur", ocr.getString("language"))
        assertEquals(1.0, ocr.getDouble("resolution"), 0.0)
        assertTrue(ocr.getBoolean("binarize"))
        listOf("language=fra", "resolution=3", "binarize=maybe", "callback=anything", "language=eng language=tur")
            .forEach { assertTrue(it, decide("scan this PDF and extract the text $it") is AssistantPdfTools.Decision.Clarify) }
        assertTrue(decide("extract the text from this PDF language=eng") is AssistantPdfTools.Decision.Clarify)
        val quoted = run("scan this PDF and extract the text whitelist=\"then compress\"")
        assertEquals(listOf("ocr-pdf", "pdf-to-text"), quoted.steps.map { it.tool })
        assertEquals("then compress", quoted.steps[0].params.getString("whitelist"))
    }

    @Test fun naturalTextAliasesCannotAuthorizeQuotesConditionsOrExtraAndActions() {
        listOf("\"scan this PDF and extract the text\"", "If I ask, scan this PDF and extract the text",
            "Do not scan this PDF and extract the text", "The document says scan this PDF and extract the text",
            "scan this PDF and extract the text unless I object", "What happens if I scan this PDF and extract the text?")
            .forEach { assertFalse(it, AssistantPdfTools.requested(it, true)) }
        listOf("scan this PDF and extract the text and delete pages 1", "scan this PDF and extract the text and upload it",
            "scan this PDF and extract the text pages 1", "extract the text from this PDF and compress this PDF")
            .forEach { assertTrue(it, decide(it) is AssistantPdfTools.Decision.Clarify) }
    }

    @Test fun naturalTextStepsRetainPdfAndWorkflowBounds() {
        val phrase = "scan this PDF and extract the text"
        assertTrue(decide(phrase, emptyList()) is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide(phrase, listOf(LumoAttachment("scan.png"))) is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide("$phrase then compress this PDF") is AssistantPdfTools.Decision.Clarify)
        assertTrue(decide((1..5).joinToString(" then ") { phrase }) is AssistantPdfTools.Decision.Clarify)
        assertEquals(listOf("compress-pdf", "ocr-pdf", "pdf-to-text"), run("compress this PDF then $phrase").steps.map { it.tool })
    }
}
