package com.plasticbuild.ripple

import android.os.Looper
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDAcroForm
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.UUID

/** Real PDF parsing/writing and the actual Send/history paths. No provider, network or browser. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LocalPdfToolTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun prepare() {
        PDFBoxResourceLoader.init(app)
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        ChatRoutingSettings.setLocalOnly(app,true)
    }
    private fun document(vararg labels:String, form:Boolean=false,emptyForm:Boolean=false):LumoAttachment {
        val bytes=PDDocument().use { document ->
            labels.forEach { label ->
                val page=PDPage();document.addPage(page)
                PDPageContentStream(document,page).use { stream ->
                    stream.beginText();stream.setFont(PDType1Font.HELVETICA,12f)
                    stream.newLineAtOffset(36f,700f);stream.showText(label);stream.endText()
                }
            }
            if(form||emptyForm) document.documentCatalog.acroForm=PDAcroForm(document).also { acroForm ->
                if(form)acroForm.fields.add(PDTextField(acroForm).apply { partialName="Test field" })
            }
            ByteArrayOutputStream().also(document::save).toByteArray()
        }
        return LumoAttachment("Synthetic.pdf",pdf=LumoPdf.fromBytes(bytes))
    }
    private fun texts(attachment:LumoAttachment):List<String> = PDDocument.load(attachment.pdf!!.bytes).use { doc ->
        (1..doc.numberOfPages).map { page -> PDFTextStripper().apply { startPage=page;endPage=page }.getText(doc).trim() }
    }
    private suspend fun execute(command:PdfEditCommand,vararg inputs:LumoAttachment) = LocalPdfTool.execute(app,command,inputs.toList()).attachment
    private suspend fun failure(block:suspend ()->Unit):IOException {
        try { block();fail("Expected a clear PDF failure") }catch(error:IOException) { return error }
        throw AssertionError("Unreachable")
    }
    private fun chat(provider:ChatProvider=ChatProvider.LOCAL)=LumoConversation(app,null,null,homeChat=true,provider=provider,
        completion=ChatCompletionBackend { _,_,_,_,_ -> error("PDF edits must not invoke an AI provider") },
        placeLookup={ _,_->error("PDF edits must not contact a place provider") })
    private fun runMainTest(block:suspend CoroutineScope.()->Unit)=runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val job=scope.async(start=CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(20_000) { while(!job.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10));delay(5) } }
            job.await()
        }finally { scope.cancel();shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun finished(owner:LumoConversation) { withTimeout(10_000) { while(owner.busy)delay(1) } }

    @Test fun explicitNaturalInstructionsSelectClosedOperationsOnly() {
        assertEquals(PdfEditCommand.Extract("2,1"),LocalPdfTool.parse("Extract PDF pages 2,1"))
        assertEquals(PdfEditCommand.Extract("1-3"),LocalPdfTool.parse("Please extract pages 1-3 from this PDF."))
        assertEquals(PdfEditCommand.Delete("2"),LocalPdfTool.parse("Delete page 2 from the PDF"))
        assertEquals(PdfEditCommand.Reorder("3,1,2"),LocalPdfTool.parse("Reorder PDF pages 3,1,2"))
        assertEquals(PdfEditCommand.Rotate("all",270),LocalPdfTool.parse("Rotate PDF pages all counterclockwise"))
        assertEquals(PdfEditCommand.Rotate("1",180),LocalPdfTool.parse("Rotate PDF page 1 180 degrees"))
        assertEquals(PdfEditCommand.Merge,LocalPdfTool.parse("Combine attached PDFs"))
        assertEquals(PdfEditCommand.AddText("1","APPROVED128","bottom"),LocalPdfTool.parse("Add text \"APPROVED128\" to PDF page 1 at the bottom"))
        listOf("Don't delete PDF page 1","\"Delete PDF page 1\"","Example: Delete PDF page 1","If I delete PDF page 1",
            "Delete PDF page 1; merge PDFs","https://example.test/Delete PDF page 1","Pretend to rotate PDF page 1 clockwise").forEach {
            assertNull(it,LocalPdfTool.parse(it));assertFalse(it,LocalPdfTool.handles(it,true))
        }
        assertNull(LocalPdfTool.parse("Change existing PDF text to hello"))
        assertTrue(LocalPdfTool.handles("Change existing PDF text to hello",true))
        listOf("Change model to another one","Remove assistant","Add a reminder","Delete my account").forEach {
            assertFalse("Historical PDF must not capture unrelated commands: $it",LocalPdfTool.handles(it,true))
        }
    }
    @Test fun pageSelectionsAreBoundedAndRejectAmbiguousRanges() {
        assertEquals(listOf(2,0,1),LocalPdfTool.pages("3,1-2",3))
        listOf("0","4","2-1","1,1","1-3,2","1,","1 2","999999").forEach {
            try { LocalPdfTool.pages(it,3);fail(it) }catch(_:IOException) { }
        }
    }
    @Test fun retainedBytesAreImmutableAndAreNeverConvertedToModelText() {
        val raw="%PDF-1.4\nSENSITIVE_ORIGINAL_BYTES".toByteArray()
        val pdf=LumoPdf.fromBytes(raw);val id=pdf.id
        raw.fill(0);pdf.bytes.fill(0)
        assertEquals(id,pdf.id);assertTrue(String(pdf.bytes).contains("SENSITIVE_ORIGINAL_BYTES"))
        assertEquals(pdf,LumoPdf.fromBytes(pdf.bytes))
        val attachment=LumoAttachment("Private.pdf",pdf=pdf)
        val message=LumoMessage("user","Rotate PDF page 1 clockwise",listOf(attachment))
        assertFalse(chatMessageText(message).contains("SENSITIVE_ORIGINAL_BYTES"))
        assertEquals(pdf.size,attachment.bytes)
    }
    @Test fun extractDeleteAndReorderWriteRealPagesInRequestedOrderWithoutChangingOriginal()=runBlocking {
        val source=document("PAGE_ONE","PAGE_TWO","PAGE_THREE");val original=source.pdf!!.bytes
        assertEquals(listOf("PAGE_THREE","PAGE_ONE"),texts(execute(PdfEditCommand.Extract("3,1"),source)))
        assertEquals(listOf("PAGE_ONE","PAGE_THREE"),texts(execute(PdfEditCommand.Delete("2"),source)))
        assertEquals(listOf("PAGE_THREE","PAGE_ONE","PAGE_TWO"),texts(execute(PdfEditCommand.Reorder("3,1,2"),source)))
        assertArrayEquals(original,source.pdf.bytes)
        assertTrue(failure { execute(PdfEditCommand.Delete("all"),source) }.message!!.contains("At least one page"))
        assertTrue(failure { execute(PdfEditCommand.Reorder("2,1"),source) }.message!!.contains("every page"))
    }
    @Test fun rotateMergeAndTextAppendProduceValidChangedPdfBytes()=runBlocking {
        val source=document("PAGE_ONE","PAGE_TWO");val original=source.pdf!!.bytes
        val rotated=execute(PdfEditCommand.Rotate("1",90),source)
        PDDocument.load(rotated.pdf!!.bytes).use { assertEquals(90,it.getPage(0).rotation);assertEquals(0,it.getPage(1).rotation) }
        assertEquals(listOf("PAGE_ONE","PAGE_TWO","SECOND_PDF"),texts(execute(PdfEditCommand.Merge,source,document("SECOND_PDF"))))
        val stamped=execute(PdfEditCommand.AddText("1","APPROVED128"),source)
        val text=texts(stamped);assertTrue(text[0].contains("APPROVED128"));assertTrue(text[0].contains("PAGE_ONE"))
        assertEquals("PAGE_TWO",text[1]);assertFalse(original.contentEquals(stamped.pdf!!.bytes))
        assertArrayEquals(original,source.pdf.bytes)
    }
    @Test fun missingMultipleInvalidAndInteractiveInputsFailWithoutSuccess()=runBlocking {
        assertTrue(failure { execute(PdfEditCommand.Rotate("1",90)) }.message!!.contains("Attach a PDF"))
        val source=document("FIRST")
        assertTrue(failure { execute(PdfEditCommand.Rotate("1",90),source,source) }.message!!.contains("Attach one PDF"))
        assertTrue(failure { execute(PdfEditCommand.Merge,source) }.message!!.contains("two to six"))
        assertTrue(failure { execute(PdfEditCommand.Extract("2"),source) }.message!!.contains("between 1 and 1"))
        assertTrue(failure { execute(PdfEditCommand.Rotate("1",90),document("FORM",form=true)) }.message!!.contains("Interactive PDF forms"))
        assertTrue(failure { execute(PdfEditCommand.Rotate("1",90),document("EMPTY_FORM",emptyForm=true)) }.message!!.contains("Interactive PDF forms"))
        val rotated=execute(PdfEditCommand.Rotate("1",90),source)
        assertTrue(failure { execute(PdfEditCommand.AddText("1","Test"),rotated) }.message!!.contains("rotated pages"))
    }
    @Test fun actualSendUsesLocalToolForEitherProviderAndFollowupUsesReturnedPdf()=runMainTest {
        for(provider in listOf(ChatProvider.LOCAL,ChatProvider.LUMO)) {
            val owner=chat(provider);val source=document("PAGE_ONE","PAGE_TWO");val original=source.pdf!!.bytes
            try {
                assertTrue(owner.stageAttachment { source });assertTrue(owner.send("Extract PDF pages 2,1"));finished(owner)
                assertNull(owner.error);assertNull(owner.onlineConsentPending)
                assertEquals(RequestPhase.COMPLETED,owner.messages.first().request!!.phase)
                assertEquals(listOf(ToolPhase.STARTED,ToolPhase.SUCCEEDED),owner.messages.first().request!!.events.map { it.phase })
                assertEquals(listOf(LocalPdfTool.NAME),owner.messages.last().tools)
                assertEquals(listOf("PAGE_TWO","PAGE_ONE"),texts(owner.messages.last().attachments.single()))
                assertTrue(owner.send("Delete PDF page 2"));finished(owner)
                assertNull(owner.error);assertEquals(listOf("PAGE_TWO"),texts(owner.messages.last().attachments.single()))
                assertArrayEquals(original,source.pdf.bytes)
                assertTrue(ChatRoutingSettings.localOnly(app));assertTrue(owner.stagedAttachments.isEmpty())
            }finally { owner.close() }
        }
    }
    @Test fun capabilitiesKeepStagedPdfAndUnsupportedEditNeverInventsOutput()=runMainTest {
        val owner=chat();val source=document("ORIGINAL")
        try {
            owner.stageAttachment { source };owner.draft="Keep my draft"
            assertTrue(owner.showPdfCapabilities());assertEquals("Keep my draft",owner.draft)
            assertSame(source,owner.stagedAttachments.single());assertTrue(owner.messages.last().text.contains("Extract PDF pages"))
            assertTrue(owner.send("Rewrite existing PDF text"));finished(owner)
            assertNull(owner.error);assertTrue(owner.messages.last().text.contains("No file was changed"))
            assertTrue(owner.messages.last().attachments.isEmpty());assertTrue(owner.messages.last().tools.isEmpty())
        }finally { owner.close() }
    }
    @Test fun historicalPdfDoesNotStealALaterRealSettingsChange()=runMainTest {
        val owner=chat();BrowserLinks.setUseDefault(app,true)
        try {
            owner.restore(listOf(LumoMessage("user","An old document",listOf(document("OLDER_PDF")))),"")
            assertTrue(owner.send("Change default browser to off"));finished(owner)
            assertNull(owner.error);assertFalse(BrowserLinks.useDefault(app))
            assertTrue(owner.messages.last().text.contains("Default browser"))
            assertFalse(owner.messages.last().text.contains("supported PDF edit"))
            assertTrue(owner.messages.last().attachments.isEmpty())
        }finally { owner.close() }
    }
    @Test fun missingOrNonPdfCurrentAttachmentCannotSilentlyEditHistoricalPdf()=runMainTest {
        for(withHistory in listOf(false,true)) {
            val owner=chat()
            try {
                if(withHistory) {
                    owner.restore(listOf(LumoMessage("user","Old",listOf(document("OLD")))),"")
                    owner.stageAttachment { LumoAttachment("New text.txt",text="NEW FILE") }
                }
                assertTrue(owner.send("Rotate PDF page 1 clockwise"));finished(owner)
                assertTrue(owner.error.orEmpty().contains("Attach a PDF"))
                assertEquals(RequestPhase.FAILED,owner.messages.last { it.role=="user" }.request!!.phase)
                assertTrue(owner.messages.filter { it.role=="assistant" }.all { it.attachments.isEmpty() })
            }finally { owner.close() }
        }
    }
    @Test fun historyRetainsExactOriginalAndEditedFilesAndRejectsCorruption()=runBlocking {
        val original=document("PAGE_ONE","PAGE_TWO")
        val edited=execute(PdfEditCommand.Extract("2"),original)
        val id=UUID.randomUUID().toString();val now=System.currentTimeMillis()
        val record=StoredLumoChat(id,"PDF edit",now,now,listOf(LumoMessage("user","Extract PDF page 2",listOf(original)),LumoMessage("assistant","Done",listOf(edited))),"")
        try {
            ChatHistoryStore.save(app,record)
            val folder=File(app.noBackupFilesDir,"lumo-chats/$id")
            val manifest=File(folder,"chat.json").readText()
            assertFalse(manifest.contains("PAGE_ONE"));assertEquals(2,folder.listFiles()!!.count { it.extension=="pdf" })
            val restored=ChatHistoryStore.load(app,id)!!
            assertArrayEquals(original.pdf!!.bytes,restored.messages[0].attachments.single().pdf!!.bytes)
            assertArrayEquals(edited.pdf!!.bytes,restored.messages[1].attachments.single().pdf!!.bytes)
            val file=File(folder,"${original.pdf.id}.pdf");val corrupt=file.readBytes();corrupt[corrupt.lastIndex]=(corrupt.last()+1).toByte();file.writeBytes(corrupt)
            try { ChatHistoryStore.load(app,id);fail("Corrupted PDF must not be restored") }catch(_:IOException) { }
        }finally { ChatHistoryStore.delete(app,id) }
    }
    @Test fun pdfContentChangesAdvanceRevisionEvenWhenNameAndOtherFieldsMatch() {
        val first=LumoAttachment("Same.pdf",pdf=LumoPdf.fromBytes("%PDF-1.4\nFIRST".toByteArray()))
        val second=LumoAttachment("Same.pdf",pdf=LumoPdf.fromBytes("%PDF-1.4\nOTHER".toByteArray()))
        val message=LumoMessage("assistant","Done",listOf(first))
        val revision=ChatContentRevision(1)
        val original=revision.version(listOf(message),"","local","home",10)
        assertEquals(original,revision.version(listOf(message.copy(attachments=listOf(first.copy(pdf=LumoPdf.fromBytes(first.pdf!!.bytes))))),"","local","home",20))
        assertTrue(revision.version(listOf(message.copy(attachments=listOf(second))),"","local","home",30)>original)
    }
}
