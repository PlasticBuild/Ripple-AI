package com.plasticbuild.ripple

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

class InlinePdfPreviewOwnerTest {
    @Test fun cancelledNativeRenderKeepsItsLeaseUntilActualCompletionAndCannotPublish() = runBlocking {
        val lane = Mutex(); val native = CompletableDeferred<Unit>(); val started = CompletableDeferred<Unit>()
        val discarded = mutableListOf<String>(); var successorStarted = false
        val first = InlinePdfPreviewOwner({ true }, { index, _ ->
            started.complete(Unit); native.await(); InlinePdfPreviewPage(index, 2, "old")
        }, discarded::add, Dispatchers.Default, lane)
        val second = InlinePdfPreviewOwner({ true }, { index, _ ->
            successorStarted = true; InlinePdfPreviewPage(index, 2, "new")
        }, discarded::add, Dispatchers.Unconfined, lane)
        val old = async(start = CoroutineStart.UNDISPATCHED) { first.render(0, 600) }
        started.await(); old.cancel()
        val next = async(start = CoroutineStart.UNDISPATCHED) { second.render(1, 600) }
        assertFalse(successorStarted); assertFalse(old.isCompleted)
        native.complete(Unit)
        assertEquals("new", withTimeout(2_000) { next.await() }.frame)
        old.join(); assertTrue(old.isCancelled); assertEquals(listOf("old"), discarded)
    }

    @Test fun ownerRetirementDuringWorkDiscardsTheUnpublishedPage() = runBlocking {
        val native = CompletableDeferred<Unit>(); val started = CompletableDeferred<Unit>()
        val discarded = mutableListOf<String>()
        val owner = InlinePdfPreviewOwner({ true }, { index, _ ->
            started.complete(Unit); native.await(); InlinePdfPreviewPage(index, 1, "private")
        }, discarded::add, Dispatchers.Unconfined, Mutex())
        val result = async(start = CoroutineStart.UNDISPATCHED) { owner.render(0, 600) }
        started.await(); owner.retire(); owner.retire(); native.complete(Unit)
        result.join(); assertTrue(result.isCancelled); assertEquals(listOf("private"), discarded)
        assertFalse(owner.mayPublish())
    }

    @Test fun workspaceOrConversationLossIsRecheckedAfterRendering() = runBlocking {
        var available = true; val discarded = mutableListOf<String>()
        val owner = InlinePdfPreviewOwner({ available }, { index, _ ->
            available = false; InlinePdfPreviewPage(index, 1, "stale")
        }, discarded::add, Dispatchers.Unconfined, Mutex())
        val result = async { owner.render(0, 600) }; result.join()
        assertTrue(result.isCancelled); assertEquals(listOf("stale"), discarded)
    }

    @Test fun unavailableOwnerNeverStartsRendering() = runBlocking {
        var calls = 0
        val owner = InlinePdfPreviewOwner({ false }, { index, _ ->
            calls++; InlinePdfPreviewPage(index, 1, "no")
        }, {}, Dispatchers.Unconfined, Mutex())
        val result = async { owner.render(0, 600) }; result.join()
        assertTrue(result.isCancelled); assertEquals(0, calls)
    }

    @Test fun completedRenderReturnsExactPageAndLeavesItsDisplayedFrameAlive() = runBlocking {
        val discarded = mutableListOf<String>()
        val owner = InlinePdfPreviewOwner({ true }, { index, _ -> InlinePdfPreviewPage(index, 50, "page") },
            discarded::add, Dispatchers.Unconfined, Mutex())
        assertEquals(InlinePdfPreviewPage(7, 50, "page"), owner.render(7, 600))
        owner.retire(); assertTrue(discarded.isEmpty())
    }

    @Test fun renderFailureReleasesLeaseForAnotherPreview() = runBlocking {
        val lane = Mutex()
        val broken = InlinePdfPreviewOwner<String>({ true }, { _, _ -> throw java.io.IOException("fixture") },
            {}, Dispatchers.Unconfined, lane)
        try { broken.render(0, 600); fail("Expected render failure") } catch (_: java.io.IOException) { }
        val next = InlinePdfPreviewOwner({ true }, { index, _ -> InlinePdfPreviewPage(index, 1, "new") },
            {}, Dispatchers.Unconfined, lane)
        assertEquals("new", withTimeout(2_000) { next.render(0, 600) }.frame)
    }

    @Test fun ordinaryPagePreservesAspectRatioWithinBoundedResolution() {
        val (w,h) = InlinePdfPreviewSize.fit(612, 792, 900)
        assertEquals(900, w); assertTrue(kotlin.math.abs(w.toDouble()/h - 612.0/792) < .002)
        assertTrue(w.toLong()*h <= InlinePdfPreviewSize.MAX_PIXELS)
    }

    @Test fun giantAndExtremeAspectPagesCannotOverflowOrExceedPixelBudget() {
        for ((originalW, originalH) in listOf(Int.MAX_VALUE to Int.MAX_VALUE, 1 to Int.MAX_VALUE,
            Int.MAX_VALUE to 1, 1600 to 1600, 1000 to 800)) {
            val (w,h) = InlinePdfPreviewSize.fit(originalW, originalH, 1200)
            assertTrue(w in 1..1200); assertTrue(h in 1..1600)
            assertTrue(w.toLong()*h <= InlinePdfPreviewSize.MAX_PIXELS)
        }
    }

    @Test fun malformedPageBoxesAreRejectedBeforeBitmapAllocation() {
        for ((w,h) in listOf(0 to 1, 1 to 0, -1 to 1)) {
            try { InlinePdfPreviewSize.fit(w,h,600); fail("Invalid page accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
