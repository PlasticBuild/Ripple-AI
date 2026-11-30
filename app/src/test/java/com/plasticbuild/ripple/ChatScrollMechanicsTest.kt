package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ChatScrollMechanicsTest {
    @Test fun defaultRestoresHistoryOnceButNeverFollowsLaterTokensOrCompletion() {
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE),
            ChatScrollMechanics.target(false, true, false, false, false, 42, true, false, true))
        listOf(false, true).forEach { busy ->
            listOf(false, true).forEach { completed ->
                assertNull(ChatScrollMechanics.target(true, true, false, false, false,
                    42, busy, completed, true))
            }
        }
        assertNull(ChatScrollMechanics.target(false, false, false, false, false, 42, true, false, true))
    }

    @Test fun sendOnlyModeJumpsOnceForAnAcceptedOwnTurnEvenWhileReadingHistory() {
        val turn = ChatScrollMechanics.SentTurn(4)
        assertFalse(turn.pending(4))
        assertTrue(turn.pending(5))
        assertEquals(ChatScrollMechanics.Target(41),
            ChatScrollMechanics.target(true, false, false, false, false, 42, true, false,
                true, autoFollow = false, sentMessage = turn.pending(5)))
        turn.consume(5)
        assertFalse(turn.pending(5))
        assertNull(ChatScrollMechanics.target(true, true, false, false, false, 42, true, true,
            true, autoFollow = false, sentMessage = turn.pending(5)))
        assertTrue(turn.pending(6))
    }

    @Test fun oneShotSendTargetsTheOpeningEvenIfTheFirstReplyIsAlreadyComplete() {
        for (initialized in listOf(false, true)) for (busy in listOf(false, true)) {
            assertEquals(ChatScrollMechanics.Target(41, 0), ChatScrollMechanics.target(
                initialized, true, false, false, false, 42, busy, !busy, true, sentMessage = true))
        }
    }

    @Test fun sendOnlyModeRespectsActiveMenuSearchAndGestureAndEmptyTranscript() {
        assertNull(ChatScrollMechanics.target(true, false, true, false, false, 42, true, false,
            true, autoFollow = false, sentMessage = true))
        assertNull(ChatScrollMechanics.target(true, false, false, true, false, 42, true, false,
            true, autoFollow = false, sentMessage = true))
        assertNull(ChatScrollMechanics.target(true, false, false, false, true, 42, true, false,
            true, autoFollow = false, sentMessage = true))
        assertNull(ChatScrollMechanics.target(true, false, false, false, false, 0, true, false,
            true, autoFollow = false, sentMessage = true))
    }

    private fun target(initialized: Boolean = true, following: Boolean = true,
        menuOpen: Boolean = false, searching: Boolean = false, scrolling: Boolean = false,
        count: Int = 42, busy: Boolean = true, completed: Boolean = false, forward: Boolean = true) =
        ChatScrollMechanics.target(initialized, following, menuOpen, searching, scrolling,
            count, busy, completed, forward, autoFollow = true)

    @Test fun restoredHistoryStartsAtLatestOnceIncludingAnActiveReply() {
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target(initialized = false))
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target(initialized = false, busy = false))
        assertNull(target(busy = false))
    }

    @Test fun emptyHistoryDoesNotConsumeInitialRestore() {
        assertNull(target(initialized = false, count = 0))
        assertNull(target(initialized = false, count = -1))
        assertEquals(ChatScrollMechanics.Target(0, Int.MAX_VALUE), target(initialized = false, count = 1))
    }

    @Test fun activeStreamGrowthTargetsTheTailAndAlreadyBottomDoesNotLoop() {
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target())
        assertEquals(ChatScrollMechanics.Target(42, Int.MAX_VALUE), target(count = 43))
        assertNull(target(forward = false))
    }

    @Test fun manualHistoryNeverMovesOnSendStreamCompletionOrRestore() {
        assertNull(target(following = false))
        assertNull(target(following = false, busy = false, completed = true))
        assertNull(target(following = false, initialized = false))
    }

    @Test fun menuSuspendsBothActiveAndCompletionCatchupUntilClosed() {
        assertNull(target(menuOpen = true))
        assertNull(target(menuOpen = true, busy = false, completed = true))
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target(busy = false, completed = true))
        assertNull(target(menuOpen = false, following = false, busy = false, completed = true))
    }

    @Test fun historySearchAndOngoingGesturesBlockQueuedAutomaticMoves() {
        assertNull(target(searching = true))
        assertNull(target(searching = true, completed = true))
        assertNull(target(scrolling = true))
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target(scrolling = false))
    }

    @Test fun finalReplyCatchesItsTailButUnsubmittedIdleAppendDoesNotFollow() {
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target(busy = false, completed = true))
        assertEquals(ChatScrollMechanics.Target(41, Int.MAX_VALUE), target(busy = false, completed = true, forward = false))
        assertNull(target(busy = false, completed = false))
    }

    @Test fun onlyFiniteUpwardMotionDetachesNotTapDownwardOrInvalidCoordinates() {
        assertTrue(ChatScrollMechanics.isUpward(.1f))
        listOf(-1f, 0f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach {
            assertFalse(ChatScrollMechanics.isUpward(it))
        }
    }

    @Test fun cancellationRestoresRenderedAnchorAfterPublicPositionChangesBeforeMeasure() {
        val queue = ChatScrollMechanics.QueuedFollow()
        val rendered = Any()
        queue.beforeRequest(rendered, 8, 24)
        // Compose now exposes a queued tail even though the same layout is on screen.
        queue.beforeRequest(rendered, 41, Int.MAX_VALUE)
        assertEquals(ChatScrollMechanics.Target(8, 24), queue.cancel(rendered))
        assertNull(queue.cancel(rendered))
    }

    @Test fun aNewMeasuredLayoutInvalidatesOldCancellationAndCapturesItsOwnExactOffset() {
        val queue = ChatScrollMechanics.QueuedFollow()
        val before = Any()
        val measured = Any()
        queue.beforeRequest(before, 8, 24)
        assertNull(queue.cancel(measured))
        queue.beforeRequest(measured, 40, 137)
        assertEquals(ChatScrollMechanics.Target(40, 137), queue.cancel(measured))
    }

    @Test fun jumpButtonTracksVisiblePartWithoutLeavingTheMessage() {
        assertEquals(0, ChatScrollMechanics.jumpButtonOffset(120, 1200, 48))
        assertEquals(320, ChatScrollMechanics.jumpButtonOffset(-320, 1200, 48))
        assertEquals(1152, ChatScrollMechanics.jumpButtonOffset(-1400, 1200, 48))
        assertEquals(0, ChatScrollMechanics.jumpButtonOffset(-50, 24, 48))
    }

    @Test fun extremeOffscreenCoordinatesCannotOverflowButtonPlacement() {
        assertEquals(Int.MAX_VALUE - 48,
            ChatScrollMechanics.jumpButtonOffset(Int.MIN_VALUE, Int.MAX_VALUE, 48))
        assertEquals(0, ChatScrollMechanics.jumpButtonOffset(Int.MAX_VALUE, Int.MAX_VALUE, 48))
    }
}
