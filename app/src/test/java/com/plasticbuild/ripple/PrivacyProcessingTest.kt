package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class PrivacyProcessingTest {
    private val app get()=RuntimeEnvironment.getApplication()
    @Test fun summaryDeadlineIsVisibleButCallerCancellationIsPreserved() = runBlocking {
        try {
            PrivacyProcessing.boundedDescription(10) { awaitCancellation() }
            fail("missing timeout error")
        } catch (error: IOException) { assertTrue(error.message.orEmpty().contains("timed out")) }
        val cancelled = CancellationException("stopped")
        try {
            PrivacyProcessing.boundedDescription { throw cancelled }
            fail("lost cancellation")
        } catch (error: CancellationException) { assertEquals(cancelled.message, error.message) }
    }
    @Test fun compactSummaryHonorsExplicitSelections() {
        val auto = RustInferenceWorkerBackend.AUTOMATIC
        assertEquals(LocalModelCatalog.quality.id, LocalModelManager.descriptionPreference(null,true,auto))
        assertEquals(LocalModelCatalog.quality.id, LocalModelManager.descriptionPreference(null,true,RustInferenceWorkerBackend.CPU))
        assertNull(LocalModelManager.descriptionPreference(null,false,auto))
        assertEquals("chosen",LocalModelManager.descriptionPreference("chosen",true,auto))
        assertNull(LocalModelManager.descriptionPreference(null,true,RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
    }
    private val secretPhoto=PhotoPrivacyFixtures.JPEG
    private val secretDocument="PRIVATE_DOCUMENT_CONTENT_123"
    private val history get()=listOf(
        LumoMessage("user","Explain these",listOf(LumoAttachment("private-bank-photo.jpg",listOf(LumoImage(secretPhoto)))),id="photo-turn"),
        LumoMessage("assistant","Earlier reply",id="assistant-turn"),
        LumoMessage("user","Compare this document",listOf(LumoAttachment("private-account.txt",text=secretDocument)),id="document-turn"),
    )
    @Before fun clear() { app.getSharedPreferences("circle_custom",0).edit().clear().commit() }

    @Test fun privacyDefaultsOffAndPreservesOriginalRequestIdentity(): Unit=runBlocking {
        val original=history
        assertFalse(PrivacyProcessingSettings.enabled(app))
        val result=PrivacyProcessing.prepare(app,original,"normal instructions")
        assertSame(original,result.history);assertEquals("normal instructions",result.systemPrompt)
        val photoUrl = LumoProtocol.payload(result.history).getJSONArray("messages").getJSONObject(1)
            .getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url")
        assertEquals("data:image/jpeg;base64,$secretPhoto", photoUrl)
    }
    @Test fun everyHistoricalAttachmentIsReplacedWithoutChangingUiOrPersistedMessages(): Unit=runBlocking {
        val original=history;var calls=0
        val result=PrivacyAttachmentSanitizer().transform(original,"pinned-model") {
            calls++;PrivacyAttachmentSummary("A limited local description.")
        }
        assertEquals(2,calls);assertEquals(original.map{it.id},result.map{it.id})
        assertEquals(original.map{it.displayText},result.map{it.displayText})
        assertTrue(result.all{it.attachments.isEmpty()})
        assertEquals(secretPhoto,original.first().attachments.single().images.single().jpeg)
        assertEquals(secretDocument,original.last().attachments.single().text)
        assertEquals("Explain these",original.first().text)
        assertTrue(result.first().text.contains("local_attachment_summary"))
        assertFalse(result.first().text.contains("private-bank-photo.jpg"))
    }
    @Test fun hiddenScreenPromptCannotReplayFullOcrWithThePrivateSummary(): Unit=runBlocking {
        val original=LumoMessage("user","RAW_PRIVATE_SCREEN_OCR_AND_INTERNAL_INSTRUCTIONS",listOf(LumoAttachment("screen",listOf(LumoImage(secretPhoto)))),displayText=null)
        val safe=PrivacyAttachmentSanitizer().transform(listOf(original),"model") { PrivacyAttachmentSummary("A limited visible-scene summary.") }
        val wire=LumoProtocol.payload(safe).toString()
        assertFalse(wire.contains("RAW_PRIVATE_SCREEN_OCR"));assertFalse(wire.contains("INTERNAL_INSTRUCTIONS"))
        assertNull(safe.single().displayText)
        assertEquals("RAW_PRIVATE_SCREEN_OCR_AND_INTERNAL_INSTRUCTIONS",original.text)
    }
    @Test fun allOnlineApiProtocolSpiesReceiveSummaryOnlyAndNeverOriginalBytesOrDocument(): Unit=runBlocking {
        val outgoing=PrivacyAttachmentSanitizer().transform(history,"model") { PrivacyAttachmentSummary("A plain local summary.") }
        val protocols=ProviderKind.entries.filter{it !in setOf(ProviderKind.LOCAL,ProviderKind.BRAVE_WEBSITE,ProviderKind.GOOGLE_WEBSITE,ProviderKind.DUCK_WEBSITE)}.map{kind->
            val record=ProviderRecord("custom_test","Test",kind,"model",if(kind in setOf(ProviderKind.OPENAI_COMPATIBLE,ProviderKind.LM_STUDIO))"https://example.test/v1" else "",vision=false)
            if(kind==ProviderKind.LUMO)LumoProtocol.payload(outgoing,systemPrompt="Instructions",visualSearchPrompt=false).toString()
            else OnlineProviderProtocol.request(record,outgoing,"Instructions").bytes.toString(Charsets.UTF_8)
        }
        protocols.forEach{wire->
            assertTrue(wire.contains("A plain local summary."))
            assertFalse(wire.contains(secretPhoto));assertFalse(wire.contains(secretDocument))
            assertFalse(wire.contains("private-account.txt"));assertFalse(wire.contains("data:image"))
        }
    }
    @Test fun websitePrimaryRefusesOriginalAttachmentsBeforeStatusOrTransport(): Unit=runBlocking {
        val original=history
        val failure=runCatching { BraveWebsiteNative.complete(app,original,BraveWebsitePurpose.ANSWER,
            status={ fail("Website preparation started before attachment refusal") },explicitSend=null,
            update={ fail("Website output published before attachment refusal") }) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("Your attachments remain in Ripple"))
        assertEquals(secretPhoto,original.first().attachments.single().images.single().jpeg)
        assertEquals(secretDocument,original.last().attachments.single().text)
    }
    @Test fun localFailureNeverCallsTransportAndKeepsOriginal(): Unit=runBlocking {
        val original=history;var sent=0
        try {
            val safe=PrivacyAttachmentSanitizer().transform(original,"model") { throw IOException("Local model failed") }
            sent+=safe.size
            fail("Failure was ignored")
        } catch (_:IOException) { }
        assertEquals(0,sent);assertEquals(secretPhoto,original.first().attachments.single().images.single().jpeg)
    }
    @Test fun cancellationCannotReturnPartiallySanitizedHistory(): Unit=runBlocking {
        val entered=CompletableDeferred<Unit>();var sent=false
        val request=launch {
            PrivacyAttachmentSanitizer().transform(history,"model") { entered.complete(Unit);awaitCancellation() }
            sent=true
        }
        entered.await();request.cancelAndJoin();assertFalse(sent)
    }
    @Test fun missingModelBlocksOnlineRequestWithoutDownloading(): Unit=runBlocking {
        PrivacyProcessingSettings.setEnabled(app,true)
        var sent=false
        try { PrivacyProcessing.prepare(app,history,"instructions");sent=true;fail("Missing model was ignored") }
        catch(error:IOException){ assertTrue(error.message.orEmpty().contains("not sent online")) }
        assertFalse(sent)
        assertFalse(LocalModelManager.status.value.phase==LocalModelPhase.DOWNLOADING)
    }
    @Test fun cacheUsesContentAndPinnedRevisionAndDoesNotRerunOldAttachmentEveryTurn(): Unit=runBlocking {
        val sanitizer=PrivacyAttachmentSanitizer();var calls=0
        val original=history
        val analyze:suspend(LumoAttachment)->PrivacyAttachmentSummary={calls++;PrivacyAttachmentSummary("Summary $calls")}
        sanitizer.transform(original,"model1",analyze)
        sanitizer.transform(original+LumoMessage("assistant","Reply",id="reply2")+LumoMessage("user","More",id="more2"),"model1",analyze)
        assertEquals(2,calls)
        sanitizer.transform(original,"model2",analyze);assertEquals(4,calls)
        val changed=original.dropLast(1)+original.last().copy(attachments=listOf(LumoAttachment("changed.txt",text="new original")))
        sanitizer.transform(changed,"model2",analyze);assertEquals(5,calls)
    }
    @Test fun closingGhostEvictsItsAttachmentDescriptionsWithoutEvictingOtherConversations(): Unit=runBlocking {
        val sanitizer=PrivacyAttachmentSanitizer();var calls=0
        val analyze:suspend(LumoAttachment)->PrivacyAttachmentSummary={calls++;PrivacyAttachmentSummary("Summary $calls")}
        val ghost=history
        val ordinary=listOf(history.first().copy(id="ordinary-turn"))
        sanitizer.transform(ghost,"model",analyze);sanitizer.transform(ordinary,"model",analyze)
        assertEquals(3,calls)
        sanitizer.forgetConversations(ghost.map { it.id }.toSet())
        sanitizer.transform(ordinary,"model",analyze);assertEquals(3,calls)
        sanitizer.transform(ghost,"model",analyze);assertEquals(5,calls)
    }
    @Test fun ghostDiscardEvictsAttachmentDescriptionsFromReplacedFirstMessageBranches(): Unit=runBlocking {
        val sanitizer=PrivacyAttachmentSanitizer();val owner=GhostPrivacyCacheOwner();var calls=0
        val analyze:suspend(LumoAttachment)->PrivacyAttachmentSummary={calls++;PrivacyAttachmentSummary("Summary $calls")}
        val branches=listOf("ghost-original","ghost-edited","ghost-discarded").map { id -> listOf(history.first().copy(id=id)) }
        val ordinary=listOf(history.first().copy(id="ordinary-turn"))
        for(branch in branches) { assertTrue(owner.track(branch));sanitizer.transform(branch,"model",analyze) }
        sanitizer.transform(ordinary,"model",analyze);assertEquals(4,calls)
        // Only the original branch is visible again when the Ghost owner closes.
        sanitizer.forgetConversations(owner.finish(branches.first()).toSet())
        assertFalse(owner.track(branches.last()))
        sanitizer.transform(ordinary,"model",analyze);assertEquals(4,calls)
        for(branch in branches)sanitizer.transform(branch,"model",analyze)
        assertEquals(7,calls)
    }
    @Test fun tooManyUncachedAttachmentsFailsBeforeAnyModelOrTransport(): Unit=runBlocking {
        val attachments=List(5){LumoAttachment("$it.txt",text="document-$it")}
        var calls=0
        try { PrivacyAttachmentSanitizer().transform(listOf(LumoMessage("user","Read",attachments)),"model") { calls++;PrivacyAttachmentSummary("summary") };fail("Unbounded local analysis") }
        catch(_:IOException){ }
        assertEquals(0,calls)
    }
    @Test fun fullDocumentEchoIsRejectedInsteadOfForwardedAsASummary(): Unit=runBlocking {
        val text="sensitive document details ".repeat(8)
        try { PrivacyAttachmentSanitizer().transform(listOf(LumoMessage("user","Read",listOf(LumoAttachment("report.txt",text=text)))),"model") { PrivacyAttachmentSummary(text) };fail("Document echoed") }
        catch(_:IOException){ }
    }
    @Test fun switchingPrivacyWhilePreparingCancelsTheOldRequest(): Unit=runBlocking {
        val entered=CompletableDeferred<Unit>();var sent=false
        val request=launch {
            PrivacyProcessing.guard(app) { entered.complete(Unit);awaitCancellation();sent=true }
        }
        entered.await();PrivacyProcessingSettings.setEnabled(app,true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        withTimeout(5000){request.join()}
        assertTrue(request.isCancelled);assertFalse(sent)
    }
    @Test fun automaticGalleryReferenceIsNeverReplayedToOnlineWhilePrivacyEnabled(): Unit=runBlocking {
        PrivacyProcessingSettings.setEnabled(app,true)
        val source=listOf(LumoMessage("user","private cached OCR",displayText=null,id="local-snapshot-reference"),LumoMessage("user","Hello",id="user-message"))
        val prepared=PrivacyProcessing.prepare(app,source,"instructions")
        assertEquals(listOf("user-message"),prepared.history.map{it.id})
        assertFalse(LumoProtocol.payload(prepared.history).toString().contains("private cached OCR"))
    }
}


