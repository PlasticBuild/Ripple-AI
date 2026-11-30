package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class FunModesTest {
    private fun user(session: FunModeSession, id: Int, mode: FunMode = FunMode.JJ,
        now: Long = 0L, source: FunModeMessageSource = FunModeMessageSource.TYPED) =
        requireNotNull(session.acceptedUserMessage("synthetic-$id", source, mode, now))

    @Test fun offAndUnknownSelectionHaveNoToneOrNotice() {
        assertEquals(FunMode.OFF, FunMode.fromId(null))
        assertEquals(FunMode.OFF, FunMode.fromId("future-mode"))
        val session = FunModeSession { error("Off must not roll") }
        repeat(6) { assertNull(session.takeNotice(user(session, it, FunMode.OFF), FunMode.OFF)) }
        assertEquals("", FunModePrompt.finalAnswerStyle(FunMode.OFF))
    }

    @Test fun winningRollOffersAtMostOneTipOnThirdAndSixthTypedOrVoiceMessages() {
        val session = FunModeSession { 0 }
        for (id in 1..7) {
            val turn = user(session, id, source = if (id % 2 == 0) FunModeMessageSource.VOICE else FunModeMessageSource.TYPED)
            assertEquals(id, turn.userMessages)
            assertEquals(if (id % 3 == 0) FunModeNotice.PretendTip else null, session.takeNotice(turn, FunMode.JJ))
            assertNull(session.takeNotice(turn, FunMode.JJ))
        }
    }

    @Test fun jjHasOneWinningOutcomeAndOnlyRollsEveryThirdAcceptedMessage() {
        for (roll in 0..4) {
            var calls = 0
            val session = FunModeSession { calls++; roll }
            for (id in 1..10) {
                val turn = user(session, id)
                assertEquals(id / 3, calls)
                assertEquals(if (id % 3 == 0 && roll == 0) FunModeNotice.PretendTip else null,
                    session.takeNotice(turn, FunMode.JJ))
                assertSame(turn, user(session, id))
                assertEquals(id / 3, calls)
                assertNull(session.takeNotice(turn, FunMode.JJ))
            }
        }
    }

    @Test fun toolSystemRetryRestoreAndAutomaticEventsNeverCount() {
        val session = FunModeSession { 0 }
        val first = user(session, 1)
        FunModeMessageSource.entries.filter { !it.counts }.forEach {
            assertNull(session.acceptedUserMessage("non-user-${it.name}", it, FunMode.JJ, 1L))
        }
        assertSame(first, user(session, 1))
        assertEquals(2, user(session, 2).userMessages)
        assertEquals(FunModeNotice.PretendTip, session.takeNotice(user(session, 3), FunMode.JJ))
    }

    @Test fun duplicateAcceptedMessageIdDoesNotCountOrRepeatItsNotice() {
        val session = FunModeSession { 0 }
        user(session, 1); user(session, 2)
        val third = user(session, 3)
        assertSame(third, user(session, 3, source = FunModeMessageSource.VOICE))
        assertEquals(FunModeNotice.PretendTip, session.takeNotice(third, FunMode.JJ))
        assertNull(session.takeNotice(user(session, 3), FunMode.JJ))
        assertEquals(4, user(session, 4).userMessages)
    }

    @Test fun sessionsIncludingGhostDoNotShareCountsOrTurnOwnership() {
        val ordinary = FunModeSession { 0 }
        val ghost = FunModeSession { 0 }
        user(ordinary, 1); user(ordinary, 2)
        user(ghost, 1); user(ghost, 2)
        val ordinaryThird = user(ordinary, 3)
        val ghostThird = user(ghost, 3)
        assertNull(ghost.takeNotice(ordinaryThird, FunMode.JJ))
        assertEquals(FunModeNotice.PretendTip, ghost.takeNotice(ghostThird, FunMode.JJ))
        assertEquals(FunModeNotice.PretendTip, ordinary.takeNotice(ordinaryThird, FunMode.JJ))
        ghost.close()
        assertNull(ghost.acceptedUserMessage("new", FunModeMessageSource.VOICE, FunMode.JJ, 0))
        assertEquals(1, user(FunModeSession(), 1).userMessages)
    }

    @Test fun switchingModesResetsCountersAndRejectsQueuedOldNotice() {
        val session = FunModeSession { 0 }
        user(session, 1); user(session, 2)
        val oldThird = user(session, 3)
        assertNull(session.takeNotice(oldThird, FunMode.MATT))
        val fresh = user(session, 4, FunMode.MATT)
        assertEquals(1, fresh.userMessages)
        assertNull(session.takeNotice(fresh, FunMode.MATT))
        session.select(FunMode.JJ)
        assertNull(session.takeNotice(oldThird, FunMode.JJ))
        assertEquals(1, user(session, 5).userMessages)
    }

    @Test fun cancellationAndLaterTurnsCannotReviveAnOldQueuedNotice() {
        val session = FunModeSession { 0 }
        user(session, 1); user(session, 2)
        val third = user(session, 3)
        session.invalidatePending()
        assertNull(session.takeNotice(third, FunMode.JJ))
        assertSame(third, user(session, 3))
        assertNull(session.takeNotice(third, FunMode.JJ))
        val fourth = user(session, 4)
        assertEquals(4, fourth.userMessages)
        assertNull(session.takeNotice(fourth, FunMode.JJ))
    }

    @Test fun mattHasExactlyOneTriggerAmongFiveEqualRollOutcomesFromThirdMessage() {
        var triggers = 0
        for (roll in 0..4) {
            var calls = 0
            val session = FunModeSession { calls++; roll }
            assertNull(session.takeNotice(user(session, 1, FunMode.MATT), FunMode.MATT))
            assertNull(session.takeNotice(user(session, 2, FunMode.MATT), FunMode.MATT))
            assertEquals(0, calls)
            val notice = session.takeNotice(user(session, 3, FunMode.MATT, 20L), FunMode.MATT)
            assertEquals(1, calls)
            if (notice != null) { triggers++; assertEquals(FunModeNotice.MattBreak(20L + FunModeSession.BREAK_MS), notice) }
        }
        assertEquals(1, triggers)
    }

    @Test fun mattCooldownUsesElapsedTimeAndNeverRejectsCoreUserMessages() {
        var calls = 0
        val session = FunModeSession { calls++; 0 }
        user(session, 1, FunMode.MATT); user(session, 2, FunMode.MATT)
        val third = user(session, 3, FunMode.MATT, 100L)
        assertEquals(FunModeNotice.MattBreak(100L + FunModeSession.BREAK_MS), session.takeNotice(third, FunMode.MATT))
        val fourth = user(session, 4, FunMode.MATT, 100L + FunModeSession.BREAK_MS - 1)
        assertEquals(4, fourth.userMessages)
        assertNull(session.takeNotice(fourth, FunMode.MATT))
        assertEquals(1, calls)
        val fifth = user(session, 5, FunMode.MATT, 100L + FunModeSession.BREAK_MS)
        assertNotNull(session.takeNotice(fifth, FunMode.MATT))
        assertEquals(2, calls)
    }

    @Test fun changingMattModeClearsCooldownAndClosedSessionsDropEveryPendingEvent() {
        val session = FunModeSession { 0 }
        user(session, 1, FunMode.MATT); user(session, 2, FunMode.MATT)
        val old = user(session, 3, FunMode.MATT)
        session.select(FunMode.OFF); session.select(FunMode.MATT)
        user(session, 4, FunMode.MATT); user(session, 5, FunMode.MATT)
        val current = user(session, 6, FunMode.MATT)
        assertNull(session.takeNotice(old, FunMode.MATT))
        session.close()
        assertNull(session.takeNotice(current, FunMode.MATT))
        session.select(FunMode.JJ)
        assertNull(session.acceptedUserMessage("after-close", FunModeMessageSource.TYPED, FunMode.JJ, 0L))
    }

    @Test fun breakDeadlineSaturatesInsteadOfWrappingIntoAnImmediateReroll() {
        var calls = 0
        val session = FunModeSession { calls++; 0 }
        user(session, 1, FunMode.MATT); user(session, 2, FunMode.MATT)
        val turn = user(session, 3, FunMode.MATT, Long.MAX_VALUE - 1)
        assertEquals(FunModeNotice.MattBreak(Long.MAX_VALUE), session.takeNotice(turn, FunMode.MATT))
        assertNull(session.takeNotice(user(session, 4, FunMode.MATT, Long.MAX_VALUE - 1), FunMode.MATT))
        assertEquals(1, calls)
    }

    @Test fun stylesAreFixedFinalAnswerOnlyAndDoNotInjectPromptForJj() {
        assertEquals("", FunModePrompt.finalAnswerStyle(FunMode.JJ))
        for (mode in FunMode.entries.filter { it != FunMode.OFF && it != FunMode.JJ && it != FunMode.CUSTOM }) {
            val style = FunModePrompt.finalAnswerStyle(mode)
            assertTrue(style.contains("Preserve names, quotations, translations, numbers, URLs, code and structured output exactly"))
            assertTrue(style.contains("Do not apply this style to tool calls"))
        }
        assertEquals(FunMode.OFF, FunMode.fromId("retired_mode"))
        assertTrue(FunModePrompt.finalAnswerStyle(FunMode.MATT).contains("I don't feel like it"))
        assertTrue(FunModePrompt.finalAnswerStyle(FunMode.JACK).contains("not a claim about the user's age"))
    }
}
