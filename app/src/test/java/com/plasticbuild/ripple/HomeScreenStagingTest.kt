package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE,shadows=[HostAtomicFile::class])
class HomeScreenStagingTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val tickets=mutableListOf<ScreenSelectionTicket>()
    private var oldSave: (suspend (android.content.Context,StoredLumoChat)->Unit)?=null
    private fun <T> onMain(action:suspend()->T):T=runBlocking {
        val result=CoroutineScope(Dispatchers.Main.immediate).async { action() }
        await { result.isCompleted };result.await()
    }
    private suspend fun await(ready:()->Boolean) {
        withTimeout(10_000) { while(!ready()) { shadowOf(Looper.getMainLooper()).idle();delay(10) } }
        shadowOf(Looper.getMainLooper()).idle()
    }
    @Before fun setup() {
        LumoSupport.clearHome();oldSave=LumoSupport.saveChat;LumoSupport.saveChat={_,_->}
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        onMain { ProviderRegistry.refresh(app) }
        LumoSupport.resetHome(app,ChatProvider.LOCAL)
    }
    @After fun cleanup() {
        tickets.forEach { HomeScreenSelection.cancel(it.id) };shadowOf(Looper.getMainLooper()).idle()
        LumoSupport.clearHome();oldSave?.let { LumoSupport.saveChat=it }
    }
    /** Skip only Android's screenshot service; optionally pause before its completed callback. */
    private fun capturedTicket(target:String, completed:Boolean=true):ScreenSelectionTicket {
        val conversation=requireNotNull(LumoSupport.conversation(target))
        val ticket=ScreenSelectionTicket(target,conversation.provider.key)
        assertTrue(ticket.beginCapture());if(completed)assertTrue(ticket.captured())
        val pendingType=Class.forName("com.plasticbuild.ripple.HomeScreenSelection\$Pending")
        val constructor=pendingType.declaredConstructors.first { it.parameterTypes.size==3 }.apply { isAccessible=true }
        HomeScreenSelection::class.java.getDeclaredField("pending").apply { isAccessible=true }
            .set(HomeScreenSelection,constructor.newInstance(ticket,conversation,null))
        tickets+=ticket
        return ticket
    }
    @Test fun ghostCaptureIsNeverRetainedAndOrdinaryCapturePreservesGalleryBehavior()=runBlocking {
        val ordinary=LumoSupport.homeUrl(app)
        val ordinaryTicket=onMain { capturedTicket(ordinary,completed=false) }
        assertEquals(true,onMain { HomeScreenSelection.captureRetention(ordinaryTicket.id,ordinary) })
        onMain { HomeScreenSelection.cancel(ordinaryTicket.id);LumoSupport.setGhostHome(app,true) }
        await { !LumoSupport.homeLoading }
        val ghost=LumoSupport.homeUrl(app)
        assertTrue(requireNotNull(LumoSupport.conversation(ghost)).ghost)
        val ghostTicket=onMain { capturedTicket(ghost,completed=false) }
        assertEquals(false,onMain { HomeScreenSelection.captureRetention(ghostTicket.id,ghost) })
        assertTrue(onMain { HomeScreenSelection.captured(ghostTicket.id,ghost) })
        assertNull(onMain { HomeScreenSelection.captureRetention(ghostTicket.id,ghost) })
    }
    @Test fun staleMissingCanceledAndWrongDestinationCaptureRetentionFailsClosed()=runBlocking {
        val target=LumoSupport.homeUrl(app)
        assertNull(onMain { HomeScreenSelection.captureRetention(null,null) })
        val ticket=onMain { capturedTicket(target,completed=false) }
        assertNull(onMain { HomeScreenSelection.captureRetention("old-request",target) })
        assertNull(onMain { HomeScreenSelection.captureRetention(ticket.id,"other-chat") })
        onMain { HomeScreenSelection.cancel(ticket.id) }
        assertNull(onMain { HomeScreenSelection.captureRetention(ticket.id,target) })
        val replaced=onMain { capturedTicket(target,completed=false) }
        onMain { LumoSupport.clearHome();LumoSupport.resetHome(app,ChatProvider.LOCAL) }
        assertNull(onMain { HomeScreenSelection.captureRetention(replaced.id,target) })
    }
    @Test fun actualCropReturnStagesPreviewAndRemovalWithoutSendingOrLosingAnotherPhoto()=runBlocking {
        val target=LumoSupport.homeUrl(app);val conversation=requireNotNull(LumoSupport.conversation(target))
        val existing=Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888)
        assertTrue(onMain { conversation.stageImage(existing,"Existing photo") });existing.recycle()
        val first=conversation.stagedAttachments.single()
        onMain { capturedTicket(target) }
        val crop=Bitmap.createBitmap(48,36,Bitmap.Config.ARGB_8888)
        assertTrue(onMain { HomeScreenSelection.stageSelection(app,target,crop,ownsBitmap=true) })
        await { HomeScreenSelection.completedTarget.value==target }
        assertTrue(crop.isRecycled);assertSame(first,conversation.stagedAttachments.first())
        val staged=conversation.stagedAttachments.last()
        assertEquals("Screen selection",staged.name);assertFalse(staged.images.single().preview!!.isRecycled)
        assertTrue(onMain { HomeScreenSelection.consumeCompleted(target) })
        assertFalse(onMain { HomeScreenSelection.consumeCompleted(target) })
        assertEquals(target,LumoSupport.homeUrl(app));assertEquals(ChatProvider.LOCAL,conversation.provider)
        assertEquals(0,conversation.submitted);assertTrue(conversation.messages.isEmpty())
        onMain { conversation.removeStagedAttachment(staged) }
        assertEquals(listOf(first),conversation.stagedAttachments)
    }
    @Test fun activityCoroutineDisposalDoesNotCancelOwnedCropPreparation()=runBlocking {
        val target=LumoSupport.homeUrl(app);val conversation=requireNotNull(LumoSupport.conversation(target))
        onMain { capturedTicket(target) }
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val crop=Bitmap.createBitmap(30,40,Bitmap.Config.ARGB_8888)
        val caller=CoroutineScope(Dispatchers.Main.immediate).launch {
            HomeScreenSelection.stageSelection(app,target,crop,true) { bitmap ->
                entered.complete(Unit);release.await();LumoAttachments.fromBitmap(bitmap,"Screen selection")
            }
        }
        await { entered.isCompleted };caller.cancel() // Old composition disposed during rotation.
        release.complete(Unit)
        await { HomeScreenSelection.completedTarget.value==target }
        assertEquals(1,conversation.stagedAttachments.size);assertEquals(0,conversation.submitted)
        assertTrue(HomeScreenSelection.valid(tickets.single()))
        assertTrue(onMain { HomeScreenSelection.consumeCompleted(target) })
    }
    @Test fun cancelAfterPreparationRemovesOnlyThisUnconfirmedCrop()=runBlocking {
        val target=LumoSupport.homeUrl(app);val conversation=requireNotNull(LumoSupport.conversation(target))
        val photo=Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888)
        onMain { conversation.stageImage(photo,"Keep me") };photo.recycle()
        val previous=conversation.stagedAttachments.single()
        val ticket=onMain { capturedTicket(target) }
        val crop=Bitmap.createBitmap(30,30,Bitmap.Config.ARGB_8888)
        onMain { HomeScreenSelection.stageSelection(app,target,crop,true) }
        await { HomeScreenSelection.completedTarget.value==target }
        assertEquals(2,conversation.stagedAttachments.size)
        onMain { HomeScreenSelection.cancel(ticket.id) }
        assertEquals(listOf(previous),conversation.stagedAttachments)
        assertNull(HomeScreenSelection.completedTarget.value);assertFalse(HomeScreenSelection.consumeCompleted(target))
    }
    @Test fun cancelDuringPreparationLeavesUnrelatedPendingAttachmentUntouched()=runBlocking {
        val target=LumoSupport.homeUrl(app);val conversation=requireNotNull(LumoSupport.conversation(target))
        val photo=Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888)
        onMain { conversation.stageImage(photo,"Keep me") };photo.recycle()
        val previous=conversation.stagedAttachments.single()
        val ticket=onMain { capturedTicket(target) }
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val crop=Bitmap.createBitmap(30,30,Bitmap.Config.ARGB_8888)
        onMain { HomeScreenSelection.stageSelection(app,target,crop,true) {
            entered.complete(Unit);release.await();LumoAttachments.fromBitmap(it,"Canceled crop")
        } }
        await { entered.isCompleted };onMain { HomeScreenSelection.cancel(ticket.id) };release.complete(Unit)
        await { !conversation.busy }
        assertEquals(listOf(previous),conversation.stagedAttachments);assertNull(HomeScreenSelection.completedTarget.value)
        assertEquals(0,conversation.submitted);assertTrue(crop.isRecycled)
    }
    @Test fun changedConversationCannotReceiveOrRedirectCompletedCrop()=runBlocking {
        val target=LumoSupport.homeUrl(app);val original=requireNotNull(LumoSupport.conversation(target))
        onMain { capturedTicket(target) }
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val crop=Bitmap.createBitmap(30,30,Bitmap.Config.ARGB_8888)
        onMain { HomeScreenSelection.stageSelection(app,target,crop,true) {
            entered.complete(Unit);release.await();LumoAttachments.fromBitmap(it,"Old crop")
        } }
        await { entered.isCompleted }
        onMain { LumoSupport.clearHome();LumoSupport.resetHome(app,ChatProvider.LUMO) };release.complete(Unit)
        await { crop.isRecycled }
        val replacement=requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertNotSame(original,replacement);assertTrue(replacement.stagedAttachments.isEmpty())
        assertNull(HomeScreenSelection.completedTarget.value);assertEquals(0,replacement.submitted)
    }
}
