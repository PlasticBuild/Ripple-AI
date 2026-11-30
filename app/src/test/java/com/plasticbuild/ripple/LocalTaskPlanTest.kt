package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.io.StringReader
import java.io.StringWriter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter

class LocalTaskPlanTest {
    private fun id() = UUID.randomUUID().toString()
    private val sent = 1_791_440_000_000L
    private fun split(text: String) = LocalTaskSplitter.split(text, true, true)
    private fun texts(text: String): List<String> = (split(text) as LocalTaskSplit.Tasks).spans.map { text.substring(it) }

    @Test fun splitsExactOriginalSpansAndPreservesDurationConjunctions() {
        val text = "  Set a timer for 1 hour and 5 minutes and then tell me the current date  "
        assertEquals(listOf("Set a timer for 1 hour and 5 minutes", "tell me the current date"), texts(text))
    }
    @Test fun numberedListRemovesOnlyTheListMarkers() {
        val text = "1. Explain daylight saving\n2) set an alarm for 7 am"
        assertEquals(listOf("Explain daylight saving", "set an alarm for 7 am"), texts(text))
    }
    @Test fun quotedAndCodeInstructionsNeverBecomeSeparateTasks() {
        val text = "Explain \"set an alarm; start a timer\"; tell me why `set an alarm; start a timer` is an example"
        assertEquals(listOf("Explain \"set an alarm; start a timer\"", "tell me why `set an alarm; start a timer` is an example"), texts(text))
    }
    @Test fun escapedQuotationCannotExposeAnEmbeddedCommandBoundary() {
        val text = "Explain \"say \\\"hello; set an alarm\\\" in an example\"; tell me the date"
        assertEquals(2, texts(text).size)
        assertTrue(texts(text)[0].contains("hello; set an alarm"))
    }
    @Test fun smartQuotesAndGuillemetsProtectCopiedActionText() {
        val text = "Explain ‘set an alarm; start a timer’; tell me why «set an alarm; start a timer» is an example"
        assertEquals(2, texts(text).size)
        assertTrue(texts(text).all { it.contains("alarm; start") })
    }
    @Test fun modelReferencePreloadAndNonLocalOriginsDoNotEnterPlanner() {
        val text = "set a timer for 5 minutes; set an alarm for 7 am"
        assertSame(LocalTaskSplit.NotMultiple, LocalTaskSplitter.split(text, false, true))
        assertSame(LocalTaskSplit.NotMultiple, LocalTaskSplitter.split(text, true, false))
        assertSame(LocalTaskSplit.NotMultiple, LocalTaskSplitter.split(text, true, true, selectedReference = true))
    }
    @Test fun singleRequestKeepsExistingDirectRoute() {
        assertSame(LocalTaskSplit.NotMultiple, split("can you please set a 10 minute timer?"))
        assertSame(LocalTaskSplit.NotMultiple, split("set a timer for 1 hour and 5 minutes"))
        assertSame(LocalTaskSplit.NotMultiple, split("what time is it?"))
    }
    @Test fun conditionalAndDependentTasksAskInsteadOfExecuting() {
        assertTrue(split("If it is raining set an alarm; tell me the weather") is LocalTaskSplit.AskForList)
        assertTrue(split("1. extract page 2\n2. use it to create another file") is LocalTaskSplit.AskForList)
        assertTrue(split("set an alarm; tomorrow") is LocalTaskSplit.AskForList)
    }
    @Test fun oversizedOrTooManyTasksAskForABoundedList() {
        assertTrue(split("1. " + "x".repeat(4000) + "\n2. date") is LocalTaskSplit.AskForList)
        assertTrue(split((1..9).joinToString(";") { "tell me fact $it" }) is LocalTaskSplit.AskForList)
    }
    @Test fun aSingleLongPromptKeepsTheExistingNormalRoute() {
        assertSame(LocalTaskSplit.NotMultiple, split("Explain " + "this subject ".repeat(400)))
    }

    @Test fun dependentPublicSearchSummaryKeepsTheFullOriginalQuestion() {
        val full = "Search DuckDuckGo for the official Smithsonian red panda page and summarize what it says."
        assertSame(LocalTaskSplit.NotMultiple, split(full))
    }
    @Test fun simpleAnaphoricSearchSummariesKeepTheOrdinaryRoute() {
        listOf("Find the official museum page; summarize it.",
            "Please search for the red panda article then summarize the page.",
            "Find the official museum page; briefly summarize it.",
            "1. Find the official red panda page\n2. Summarize what it says.").forEach {
            assertSame(it, LocalTaskSplit.NotMultiple, split(it))
        }
    }
    @Test fun independentSummarySubjectStillFormsItsOwnTask() {
        val full = "Search for the Smithsonian red panda page and summarize photosynthesis."
        assertEquals(listOf("Search for the Smithsonian red panda page", "summarize photosynthesis."), texts(full))
    }
    @Test fun searchSummaryFixDoesNotAbsorbAnAdditionalActionOrCondition() {
        assertEquals(3, texts("Find the official museum page; summarize it; set a timer for 5 minutes").size)
        assertTrue(split("If it is sunny search for the museum page; summarize it") is LocalTaskSplit.AskForList)
        assertTrue(split("set an alarm; summarize it") is LocalTaskSplit.Tasks)
    }
    @Test fun quotedSearchSummaryWordsDoNotChangeIndependentTaskSpans() {
        val full = "Search for \"summarize what it says\" and tell me the date"
        assertEquals(listOf("Search for \"summarize what it says\"", "tell me the date"), texts(full))
    }

    private class Fixture(text: String, kinds: List<LocalTaskKind>) {
        val messageId = UUID.randomUUID().toString()
        val messages = linkedMapOf(messageId to text)
        val reservations = mutableListOf<LocalTaskDispatchKey>()
        val writes = mutableListOf<LocalTaskPlan>()
        val ordering = mutableListOf<String>()
        var writeSucceeds = true
        var reserveSucceeds = true
        var metadataDurable = true
        val plan = LocalTaskPlan(workspaceId = "default", chatId = UUID.randomUUID().toString(),
            requestMessageId = messageId,
            tasks = (LocalTaskSplitter.split(text, true, true) as LocalTaskSplit.Tasks).spans.mapIndexed { index, range ->
                LocalTask(original = LocalTaskSpan(messageId, range.first, range.last + 1, 1_791_440_000_000L, "America/Chicago"),
                    kind = kinds[index], clockBinding = if (kinds[index] == LocalTaskKind.EXISTING_CHAT) null else "bound-${kinds[index]}")
            })
        val controller = LocalTaskPlanController(plan, messages::get, LocalTaskDispatchLedger { key ->
            ordering += "reserve"; reservations += key; reserveSucceeds
        }, { metadataDurable }) { next -> ordering += "metadata"; writes += next; writeSucceeds }
        fun advance(epoch: Long = 1, explicit: Boolean = false, enabled: Boolean = true,
                    foreground: Boolean = true, question: String? = null): LocalTaskDispatch? =
            controller.advance(enabled, foreground, epoch, explicit) { task, _, _ ->
                LocalTaskPrepared(task.kind, question, task.clockBinding)
            }
        fun reply(task: LocalTask, text: String, kind: LocalTaskKind = task.kind, question: String? = null): Boolean {
            val message = UUID.randomUUID().toString(); messages[message] = text
            return controller.reply(controller.state.id, task.id,
                LocalTaskSpan(message, 0, text.length, 1_791_440_020_000L, "America/Chicago")) { _, _, _ ->
                LocalTaskPrepared(kind, question, if (kind == LocalTaskKind.EXISTING_CHAT) null else "new-$kind")
            }
        }
    }
    private fun clockFirst() = Fixture("set an alarm for 7 am; start a 10 minute timer",
        listOf(LocalTaskKind.CLOCK_ALARM, LocalTaskKind.CLOCK_TIMER))

    @Test fun clockClaimIsDurableBeforeAnyDispatchIsReturned() {
        val f = clockFirst(); val dispatch = f.advance()!!
        assertEquals(listOf("metadata", "reserve"), f.ordering)
        assertEquals(LocalTaskStatus.DISPATCHING, f.writes.single().tasks[0].status)
        assertEquals(f.plan.workspaceId, f.reservations.single().workspaceId)
        assertEquals(f.plan.chatId, f.reservations.single().chatId)
        assertEquals(f.plan.id, f.reservations.single().planId)
        assertEquals(dispatch.taskId, f.reservations.single().taskId)
        assertEquals("set an alarm for 7 am", dispatch.originalText)
    }
    @Test fun queuedHistoryWriteDoesNotReserveUntilExactRevisionIsAcknowledged() {
        val f = clockFirst(); f.metadataDurable = false
        assertNull(f.advance())
        assertEquals(LocalTaskStatus.DISPATCHING, f.controller.state.tasks[0].status)
        assertTrue(f.reservations.isEmpty())
        assertNull(f.advance(epoch = 2)); assertTrue(f.reservations.isEmpty())
        f.metadataDurable = true
        assertNotNull(f.advance(epoch = 2))
        assertEquals(1, f.reservations.size)
        assertNull(f.advance(epoch = 3))
    }
    @Test fun failedExactRevisionReadbackLeavesReviewAndNeverClaimsClock() {
        val f = clockFirst(); f.metadataDurable = false; assertNull(f.advance())
        val saved = f.controller.state
        f.controller.clockSaveFailed(saved.id, saved.revision)
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.controller.state.tasks[0].status)
        f.metadataDurable = true
        assertNull(f.advance(epoch = 10, explicit = true)); assertTrue(f.reservations.isEmpty())
    }
    @Test fun dateRevalidationAfterAsyncSaveCannotDispatchAnExpiredAlarm() {
        val f = clockFirst(); f.metadataDurable = false; assertNull(f.advance())
        f.metadataDurable = true
        assertNull(f.advance(epoch = 2, question = "The original alarm time expired."))
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.controller.state.tasks[0].status)
        assertNull(f.controller.state.tasks[0].token); assertTrue(f.reservations.isEmpty())
    }
    @Test fun stopDuringMetadataSaveRejectsItsLateAcknowledgement() {
        val f = clockFirst(); f.metadataDurable = false; assertNull(f.advance())
        f.controller.pause(); f.metadataDurable = true
        assertNull(f.advance(epoch = 5, explicit = true)); assertTrue(f.reservations.isEmpty())
    }
    @Test fun stopThenSkipReleasesUntouchedRemainingWorkWithoutAStalePendingToken() {
        val f = clockFirst(); f.metadataDurable = false; assertNull(f.advance())
        f.controller.pause()
        assertTrue(f.controller.skip(f.plan.id, f.plan.tasks[0].id))
        f.metadataDurable = true
        val next = f.advance(epoch = 2)!!
        assertEquals(f.plan.tasks[1].id, next.taskId)
        assertEquals(1, f.reservations.size)
    }
    @Test fun ordinaryUnnumberedMultilineProseKeepsTheNormalRoute() {
        assertSame(LocalTaskSplit.NotMultiple, split("Explain this text:\nThe cat sat on the mat."))
        assertTrue(split("set an alarm; tomorrow") is LocalTaskSplit.AskForList)
    }
    @Test fun preparingFailurePausesWithoutLeavingBusyOrStartingAnAction() {
        val f = clockFirst()
        assertNull(f.controller.advance(true, true, 1) { _, _, _ -> error("Storage unavailable") })
        assertEquals(LocalTaskStatus.FAILED, f.controller.state.tasks[0].status)
        assertTrue(f.controller.state.paused); assertNull(f.controller.state.tasks[0].token)
        assertTrue(f.reservations.isEmpty())
    }
    @Test fun metadataFailureCannotLaunchOrReserveAnyClockAction() {
        val f = clockFirst(); f.writeSucceeds = false
        assertNull(f.advance()); assertTrue(f.reservations.isEmpty()); assertTrue(f.controller.state.paused)
        f.writeSucceeds = true
        assertNull(f.advance(explicit = true))
    }
    @Test fun existingOrFailedOpaqueClaimRequiresReviewAndCannotRetry() {
        val f = clockFirst(); f.reserveSucceeds = false
        assertNull(f.advance())
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.controller.state.tasks[0].status)
        assertFalse(f.controller.retryExisting(f.plan.id, f.plan.tasks[0].id))
        assertNull(f.advance(epoch = 99, explicit = true))
        assertEquals(1, f.reservations.size)
    }
    @Test fun onlyOneTaskCanBeActiveAndRepeatedAdvanceDoesNotDispatchTwice() {
        val f = clockFirst(); assertNotNull(f.advance()); assertNull(f.advance())
        assertNull(f.advance(epoch = 2, explicit = true)); assertEquals(1, f.reservations.size)
    }
    @Test fun staleAndRepeatedCompletionTokensAreIgnored() {
        val f = clockFirst(); val first = f.advance()!!
        assertFalse(f.controller.finish(first.copy(token = id()), LocalTaskOutcome.SentToClock("Opening Clock"), 1))
        assertTrue(f.controller.finish(first, LocalTaskOutcome.SentToClock("Opening Clock; check there"), 1))
        assertFalse(f.controller.finish(first, LocalTaskOutcome.SentToClock("Opening Clock again"), 2))
        assertEquals(LocalTaskStatus.SENT_TO_CLOCK, f.controller.state.tasks[0].status)
    }
    @Test fun clockHandoffYieldsUntilFreshForegroundEpochOrExplicitContinue() {
        val f = clockFirst(); val first = f.advance()!!
        assertTrue(f.controller.finish(first, LocalTaskOutcome.SentToClock("Opening Clock"), 1))
        assertNull(f.advance(epoch = 1)); assertNull(f.advance(epoch = 2, foreground = false))
        assertNotNull(f.advance(epoch = 2))
        val g = clockFirst(); val other = g.advance()!!
        g.controller.finish(other, LocalTaskOutcome.SentToClock("Opening Clock"), 1)
        assertNotNull(g.advance(epoch = 1, explicit = true))
    }
    @Test fun pausedUntouchedWorkCanContinueWithoutReplayingTheSentClockTask() {
        val f = clockFirst(); val first = f.advance()!!
        f.controller.finish(first, LocalTaskOutcome.SentToClock("Opening Clock"), 1)
        f.controller.pause()
        assertNull(f.advance(epoch = 2))
        assertTrue(f.controller.continuePending(f.plan.id))
        assertEquals(f.plan.tasks[1].id, f.advance(epoch = 2, explicit = true)!!.taskId)
        assertEquals(2, f.reservations.size)
        assertEquals(LocalTaskStatus.SENT_TO_CLOCK, f.controller.state.tasks[0].status)
    }
    @Test fun clockRevalidationFailureAfterClaimLeavesReviewInsteadOfDispatching() {
        val f = clockFirst(); val first = f.advance()!!
        assertTrue(f.controller.finish(first, LocalTaskOutcome.NeedsAnswer("The originally requested alarm date expired. No request sent."), 1))
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.controller.state.tasks[0].status)
        assertNull(f.controller.state.tasks[0].token)
        assertNull(f.advance(epoch = 100, explicit = true))
        assertFalse(f.controller.continuePending(f.plan.id))
        assertEquals(1, f.reservations.size)
    }
    @Test fun clarificationBlocksDependentTasksBeforeAnyIntent() {
        val f = clockFirst()
        assertNull(f.advance(question = "What exact time, am or pm?"))
        assertEquals(LocalTaskStatus.NEEDS_ANSWER, f.controller.state.tasks[0].status)
        assertTrue(f.reservations.isEmpty()); assertNull(f.advance(epoch = 8))
        assertTrue(f.reply(f.controller.state.tasks[0], "set an alarm for 7:30 am"))
        assertNotNull(f.advance(epoch = 8))
        assertEquals(1, f.reservations.size)
    }
    @Test fun replyRequiresSpecificPlanTaskAndCannotChangeActionType() {
        val f = clockFirst(); f.advance(question = "What time?")
        val task = f.controller.state.tasks[0]
        assertFalse(f.reply(task, "start a 5 minute timer", LocalTaskKind.CLOCK_TIMER))
        val span = LocalTaskSpan(f.messageId, 0, 3, sent, "America/Chicago")
        assertFalse(f.controller.reply(id(), task.id, span) { _, _, _ -> LocalTaskPrepared(task.kind) })
        assertFalse(f.controller.reply(f.plan.id, f.plan.tasks[1].id, span) { _, _, _ -> LocalTaskPrepared(task.kind) })
        assertEquals(LocalTaskStatus.NEEDS_ANSWER, f.controller.state.tasks[0].status)
    }
    @Test fun dispatchRetainsOriginalTimeAnchorAndBoundAlarmAcrossMidnightDelay() {
        val f = clockFirst(); val first = f.advance(epoch = 999)!!
        assertEquals(sent, first.originalAnchor.sentAtEpochMillis)
        assertEquals("America/Chicago", first.originalAnchor.zoneId)
        assertEquals("bound-CLOCK_ALARM", first.clockBinding)
        assertNull(first.clarificationAnchor)
    }
    @Test fun explicitClarificationHasItsOwnFreshAnchorWithoutReplacingOriginalSpan() {
        val f = clockFirst(); f.advance(question = "What time?")
        assertTrue(f.reply(f.controller.state.tasks[0], "set an alarm for 7:30 am"))
        val next = f.advance()!!
        assertEquals("set an alarm for 7 am", next.originalText)
        assertEquals("set an alarm for 7:30 am", next.clarificationText)
        assertEquals(sent, next.originalAnchor.sentAtEpochMillis)
        assertTrue(next.clarificationAnchor!!.sentAtEpochMillis > sent)
        assertEquals("new-CLOCK_ALARM", next.clockBinding)
    }
    @Test fun aChangedBindingCannotSilentlyReinterpretADelayedAlarm() {
        val f = clockFirst()
        val dispatch = f.controller.advance(true, true, 1) { task, _, _ ->
            LocalTaskPrepared(task.kind, clockBinding = "tomorrow-reinterpreted-later")
        }
        assertNull(dispatch); assertTrue(f.reservations.isEmpty())
        assertEquals(LocalTaskStatus.FAILED, f.controller.state.tasks[0].status)
    }
    @Test fun restorationNeverReplaysEitherInFlightOrQueuedClockTasks() {
        val f = clockFirst(); f.advance(); f.controller.restored()
        assertTrue(f.controller.state.tasks.all { it.status == LocalTaskStatus.REVIEW_REQUIRED })
        assertNull(f.advance(epoch = 100, explicit = true))
        assertFalse(f.controller.retryExisting(f.plan.id, f.plan.tasks[0].id))
        assertEquals(1, f.reservations.size)
    }
    @Test fun retirementForToggleOffWorkspaceChangeOrCloseRejectsLateCallbacks() {
        val f = clockFirst(); val first = f.advance()!!; f.controller.retire()
        assertFalse(f.controller.finish(first, LocalTaskOutcome.SentToClock("late"), 2))
        assertNull(f.advance(epoch = 100, explicit = true))
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.controller.state.tasks[0].status)
        assertEquals(LocalTaskStatus.CANCELLED, f.controller.state.tasks[1].status)
    }
    @Test fun disabledOrBackgroundEntryCannotAdvance() {
        val f = clockFirst()
        assertNull(f.advance(enabled = false)); assertNull(f.advance(foreground = false))
        assertTrue(f.reservations.isEmpty())
    }
    @Test fun textAnswersAndSupportedToolResultsHaveDifferentTruthfulStatuses() {
        val f = Fixture("explain leap years; tell me the current date",
            listOf(LocalTaskKind.EXISTING_CHAT, LocalTaskKind.EXISTING_CHAT))
        val first = f.advance()!!
        assertTrue(f.controller.finish(first, LocalTaskOutcome.Answered("A text answer"), 1))
        assertEquals(LocalTaskStatus.ANSWERED, f.controller.state.tasks[0].status)
        val second = f.advance()!!
        assertTrue(f.controller.finish(second, LocalTaskOutcome.Completed("Device clock tool"), 1))
        assertEquals(LocalTaskStatus.DONE, f.controller.state.tasks[1].status)
        assertTrue(f.reservations.isEmpty())
    }
    @Test fun onlyAnExplicitSafeExistingTaskFailureCanBeRetried() {
        val f = Fixture("explain leap years; tell me the date",
            listOf(LocalTaskKind.EXISTING_CHAT, LocalTaskKind.EXISTING_CHAT))
        val first = f.advance()!!
        f.controller.finish(first, LocalTaskOutcome.Failed("No inference reply", true), 1)
        assertTrue(f.controller.retryExisting(f.plan.id, first.taskId))
        val retried = f.advance()!!
        assertNotEquals(first.token, retried.token)
        f.controller.finish(retried, LocalTaskOutcome.Failed("A tool may already have run", false), 1)
        assertFalse(f.controller.retryExisting(f.plan.id, first.taskId))
    }
    @Test fun completedClockCannotBeRetriedOrSkippedBackIntoExecution() {
        val f = clockFirst(); val first = f.advance()!!
        f.controller.finish(first, LocalTaskOutcome.SentToClock("Opening Clock"), 1)
        assertFalse(f.controller.retryExisting(f.plan.id, first.taskId))
        assertFalse(f.controller.skip(f.plan.id, first.taskId))
        val next = f.advance(epoch = 2)!!
        assertEquals(f.plan.tasks[1].id, next.taskId)
    }
    @Test fun explicitSkipReleasesAnUncertainTaskWithoutReplayingIt() {
        val f = clockFirst(); f.reserveSucceeds = false; f.advance()
        assertTrue(f.controller.skip(f.plan.id, f.plan.tasks[0].id))
        f.reserveSucceeds = true
        assertEquals(f.plan.tasks[1].id, f.advance()!!.taskId)
        assertEquals(LocalTaskStatus.CANCELLED, f.controller.state.tasks[0].status)
    }
    private fun encoded(plan: LocalTaskPlan?): String {
        val output = StringWriter()
        JsonWriter(output).use { writer -> LocalTaskPlanCodec.write(writer, plan) { _, value ->
            value.startsWith("bound-") || value.startsWith("new-")
        } }
        return output.toString()
    }
    @Test fun optionalCodecRoundTripsActualStatusesSpansAnchorsAndBindings() {
        val f = clockFirst(); val first = f.advance()!!
        f.controller.finish(first, LocalTaskOutcome.SentToClock("Opening Clock; check there"), 1)
        val text = encoded(f.controller.state)
        val restored = JsonReader(StringReader(text)).use { reader -> LocalTaskPlanCodec.read(reader) { _, value ->
            value.startsWith("bound-")
        } }
        assertEquals(f.controller.state, restored)
        assertFalse(text.contains("set an alarm"))
        assertFalse(text.contains("start a 10 minute"))
    }
    @Test fun absentPlanRemainsBackwardCompatibleAndInvalidBindingCannotLoad() {
        assertEquals("null", encoded(null))
        assertNull(JsonReader(StringReader("null")).use { reader -> LocalTaskPlanCodec.read(reader) { _, _ -> false } })
        val text = encoded(clockFirst().plan)
        assertTrue(runCatching { JsonReader(StringReader(text)).use { reader ->
            LocalTaskPlanCodec.read(reader) { _, _ -> false }
        } }.isFailure)
    }
    @Test fun malformedActiveTokenOrCrossMessagePlanMetadataIsRejected() {
        val f = clockFirst(); f.advance()
        val active = encoded(f.controller.state)
        val token = f.controller.state.tasks[0].token!!
        assertTrue(runCatching { JsonReader(StringReader(active.replace("\"token\":\"$token\"", "\"token\":null"))).use { reader ->
            LocalTaskPlanCodec.read(reader) { _, _ -> true }
        } }.isFailure)
        val otherMessage = f.plan.copy(tasks = f.plan.tasks.mapIndexed { index, task ->
            if (index == 0) task.copy(original = task.original.copy(messageId = id())) else task
        })
        assertFalse(otherMessage.valid())
    }
}
