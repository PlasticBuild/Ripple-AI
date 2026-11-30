package com.plasticbuild.ripple

import android.os.Looper
import androidx.activity.ComponentActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LocalTaskPlanIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private inner class Fixture(scope: CoroutineScope, history: Boolean = false,
                                persist: suspend (LocalTaskPlan) -> Boolean = { true }) {
        val messages = mutableListOf<LumoMessage>()
        val existing = mutableListOf<LocalTaskDispatch>()
        val clocks = mutableListOf<ClockRequestBinding>()
        var changes = 0
        val chatId = UUID.randomUUID().toString()
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val session: LocalTaskPlanSession
        init {
            app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("chat_history_saving", history).commit()
            session = LocalTaskPlanSession(app, WorkspaceId.DEFAULT, chatId, ChatProvider.LOCAL, messages, scope,
                changed = { changes++ }, persistExact = persist, submitExisting = { existing += it; true },
                clockHandoff = { _, binding, _ -> clocks += binding; AssistantPhoneLaunchResult(true, "Opening Clock. Check it there.") })
        }
        fun send(text: String) = session.trySend(text, true, emptyList())
        fun drive(epoch: Long = 1, explicit: Boolean = false) = session.foreground(host, epoch, true, false, explicit)
    }
    @Test fun dependentSearchSummaryCannotQueueAnUnanchoredSecondTask() = onMain {
        val f = Fixture(this)
        val full = "Search DuckDuckGo for the official Smithsonian red panda page and summarize what it says."
        assertNull(f.send(full)) // Caller continues its ordinary send with the exact original text.
        f.drive()
        assertNull(f.session.state); assertNull(f.session.activeDispatch)
        assertTrue(f.messages.isEmpty()); assertTrue(f.existing.isEmpty()); assertTrue(f.clocks.isEmpty())
        assertEquals(0, f.changes)
        val accepted = LumoMessage("user", full)
        assertSame(accepted, LocalTaskPlanSession.modelHistory(listOf(accepted)).single())
        assertEquals(full, accepted.text)
    }

    @Test fun originalCompoundMessageIsVisibleButNotExecutableModelContext() = onMain {
        val f = Fixture(this)
        val full = "Explain boat names; tell me which name is shortest"
        assertEquals(true, f.send(full)); assertEquals(full, f.messages.single().displayText)
        f.drive(); assertEquals("Explain boat names", f.existing.single().originalText)
        val actual = LumoMessage("assistant", "Wren", taskPlanTaskId = f.existing.single().taskId)
        f.messages += actual
        f.session.finish(f.existing.single(), LocalTaskOutcome.Answered())
        f.drive()
        assertEquals("tell me which name is shortest", f.existing.last().originalText)
        val model = LocalTaskPlanSession.modelHistory(f.messages)
        assertFalse(model.any { it.text == full }); assertEquals(actual, model.last())
    }
    @Test fun modelQuestionPausesInsteadOfClaimingAnAnswerOrAdvancing() = onMain {
        val f = Fixture(this); f.send("Explain the attached topic; tell me its key lesson"); f.drive()
        val dispatch = f.existing.single()
        f.session.completeExisting(dispatch, LumoMessage("assistant", "Which topic would you like me to explain?"),
            ChatRequestState(phase = RequestPhase.COMPLETED), null)
        f.drive(epoch = 2)
        assertEquals(LocalTaskStatus.NEEDS_ANSWER, f.session.state!!.tasks[0].status)
        assertEquals(1, f.existing.size)
        assertNull(f.send("What is the current date?"))
        assertEquals(1, f.existing.size)
    }
    @Test fun explicitGenericReplyStaysBoundToItsTaskAndCannotBecomeClockAction() = onMain {
        val f = Fixture(this); f.send("Explain the topic; tell me one fact"); f.drive()
        f.session.finish(f.existing.single(), LocalTaskOutcome.NeedsAnswer("Which topic?"))
        val plan = f.session.state!!
        f.session.selectReply(plan.id, plan.tasks[0].id)
        assertEquals(true, f.send("set an alarm for 7 am"))
        f.drive(epoch = 2)
        assertEquals(LocalTaskKind.EXISTING_CHAT, f.existing.last().kind)
        assertEquals("set an alarm for 7 am", f.existing.last().clarificationText)
        assertTrue(f.clocks.isEmpty())
    }
    @Test fun naturalScalarReplyResolvesOnlyTheVisibleClockSlotAndYields() = onMain {
        val f = Fixture(this); f.send("set an alarm for 7; start a 10 minute timer"); f.drive()
        assertEquals(LocalTaskStatus.NEEDS_ANSWER, f.session.state!!.tasks[0].status)
        assertTrue(f.clocks.isEmpty())
        assertEquals(true, f.send("7am")); f.drive()
        assertEquals(1, f.clocks.size)
        assertEquals(LocalTaskStatus.SENT_TO_CLOCK, f.session.state!!.tasks[0].status)
        f.drive(); assertEquals(1, f.clocks.size)
        f.session.continuePlan(f.session.state!!.id, f.host, true, false)
        assertEquals(2, f.clocks.size)
        assertTrue(f.clocks.last().result is AssistantPhoneActionResult.Ready)
    }
    @Test fun conversationCountsOwnPlanAndClarificationButNotAutomaticPlanStatus() = onMain {
        app.getSharedPreferences("circle_custom", 0).edit().clear()
            .putBoolean(MultiRequestPlanPreferences.KEY, true).putBoolean("chat_history_saving", false)
            .putBoolean("assistant_help_enabled", false).commit()
        var backendCalls = 0
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ ->
                backendCalls++; error("This accepted-send check must not run a model request")
            })
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            chat.restore(listOf(LumoMessage("user", "Earlier request"), LumoMessage("assistant", "Earlier answer")), "")
            assertEquals(0, chat.sentMessageRevision)
            assertTrue(chat.send("set an alarm for 7; start a 10 minute timer"))
            assertEquals(1, chat.sentMessageRevision)
            val planId = requireNotNull(chat.currentTaskPlan()).id
            // The ambiguous alarm becomes a clarification without opening Clock or running a model.
            chat.taskPlanForeground(activity.get(), 1)
            assertEquals(LocalTaskStatus.NEEDS_ANSWER, chat.currentTaskPlan()!!.tasks.first().status)
            assertEquals(1, chat.sentMessageRevision)
            assertTrue(chat.send("7am"))
            assertEquals(2, chat.sentMessageRevision)
            assertEquals(planId, chat.currentTaskPlan()!!.id)
            assertEquals(0, backendCalls)
        } finally {
            chat.taskPlanBackground(); chat.close()
            activity.pause().stop().destroy()
        }
    }
    @Test fun knownHistorySaveFailurePreventsAnyClockClaimOrLaunch() = onMain {
        val f = Fixture(this, history = true, persist = { false })
        f.send("set an alarm for 7 am; start a 10 minute timer"); f.drive()
        assertTrue(f.clocks.isEmpty())
        yield(); delay(20)
        f.drive(epoch = 2)
        assertTrue(f.clocks.isEmpty())
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.session.state!!.tasks[0].status)
        assertNull(WorkspaceStore.preferences(app).getString(LocalTaskPlanSession.CLAIMS_KEY, null))
    }
    @Test fun exactRevisionBarrierCannotLaunchWhileSaveIsStillPending() = onMain {
        val save = CompletableDeferred<Boolean>()
        val f = Fixture(this, history = true, persist = { save.await() })
        f.send("set an alarm for 7 am; start a 10 minute timer"); f.drive()
        assertEquals(LocalTaskStatus.DISPATCHING, f.session.state!!.tasks[0].status)
        f.drive(epoch = 2); assertTrue(f.clocks.isEmpty())
        yield(); save.complete(true); delay(20); f.drive(epoch = 3)
        assertEquals(1, f.clocks.size)
        f.drive(epoch = 3); assertEquals(1, f.clocks.size)
    }
    @Test fun stopDuringPendingSaveRejectsLateAcknowledgementAndQueuedClock() = onMain {
        val save = CompletableDeferred<Boolean>()
        val f = Fixture(this, history = true, persist = { save.await() })
        f.send("set an alarm for 7 am; start a 10 minute timer"); f.drive(); yield()
        f.session.pause(); save.complete(true); delay(20); f.drive(epoch = 3)
        assertTrue(f.clocks.isEmpty())
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.session.state!!.tasks[0].status)
    }
    @Test fun restoredPendingAndSentClockTasksNeverReplay() = onMain {
        val f = Fixture(this); f.send("set an alarm for 7 am; start a 10 minute timer"); f.drive()
        assertEquals(1, f.clocks.size)
        f.session.restore(); f.drive(epoch = 20, explicit = true)
        assertEquals(1, f.clocks.size)
        assertEquals(LocalTaskStatus.SENT_TO_CLOCK, f.session.state!!.tasks[0].status)
        assertEquals(LocalTaskStatus.REVIEW_REQUIRED, f.session.state!!.tasks[1].status)
    }
    @Test fun nonClockPhoneActionsRequireSeparateSendRatherThanGenericCompletion() = onMain {
        val f = Fixture(this); f.send("open settings; tell me the current date"); f.drive()
        assertEquals(LocalTaskStatus.NEEDS_ANSWER, f.session.state!!.tasks[0].status)
        assertTrue(f.existing.isEmpty()); assertTrue(f.clocks.isEmpty())
        val plan = f.session.state!!; f.session.skip(plan.id, plan.tasks[0].id); f.drive()
        assertEquals(1, f.existing.size)
    }
    @Test fun taskStatusEditChangesHistoryContentRevision() = onMain {
        val f = Fixture(this); f.send("Explain boats; tell me one boat name")
        val revision = ChatContentRevision(1)
        val before = revision.version(f.messages, "", "local", ChatOrigin.APP, 10)
        f.drive()
        val after = revision.version(f.messages, "", "local", ChatOrigin.APP, 10)
        assertTrue(after > before)
    }
    @Test fun oldCardOrBackgroundContinueCannotReleaseTheCurrentPlan() = onMain {
        val f = Fixture(this); f.send("set an alarm for 7 am; start a 10 minute timer"); f.drive()
        assertEquals(1, f.clocks.size)
        f.session.continuePlan(UUID.randomUUID().toString(), f.host, true, false)
        assertEquals(1, f.clocks.size)
        f.session.background()
        f.session.continuePlan(f.session.state!!.id, f.host, true, false)
        assertEquals(1, f.clocks.size)
    }
    @Test fun failedPureModelTaskExposesOnlyItsOwnExplicitRetry() = onMain {
        val f = Fixture(this); f.send("Explain leap years; tell me a short example"); f.drive()
        val dispatch = f.existing.single()
        f.session.completeExisting(dispatch, null, ChatRequestState(phase = RequestPhase.FAILED), "Model stopped")
        assertTrue(f.session.state!!.tasks[0].retryable)
        assertEquals(LocalTaskStatus.FAILED, f.session.state!!.tasks[0].status)
        assertEquals(1, f.existing.size)
        f.session.retry(f.session.state!!.id, dispatch.taskId); f.drive()
        assertEquals(2, f.existing.size)
        assertEquals(dispatch.taskId, f.existing.last().taskId)
    }
    @Test fun optionalPlanMetadataRoundTripsThroughActualHistoryStore() = onMain {
        val f = Fixture(this, history = true); f.send("Explain boats; tell me one boat name")
        val now = System.currentTimeMillis()
        val before = StoredLumoChat(f.chatId, "Task list", now, now, f.messages.toList(), "", provider = "local")
        try {
            ChatHistoryStore.save(app, before)
            val read = ChatHistoryStore.load(app, f.chatId)!!
            assertEquals(before.messages.single().taskPlan, read.messages.single().taskPlan)
            assertEquals(before.messages.single().text, read.messages.single().text)
        } finally { ChatHistoryStore.delete(app, f.chatId) }
    }
    @Test fun successfulChatDeletionClearsOnlyItsOwnOpaqueClaims() = onMain {
        val f = Fixture(this, history = true); f.send("Explain boats; tell me one boat name")
        val now = System.currentTimeMillis()
        val record = StoredLumoChat(f.chatId, "Task list", now, now, f.messages.toList(), "", provider = "local")
        ChatHistoryStore.save(app, record)
        val own = "${f.chatId}/${UUID.randomUUID()}/${UUID.randomUUID()}"
        val other = "${UUID.randomUUID()}/${UUID.randomUUID()}/${UUID.randomUUID()}"
        WorkspaceStore.editPreferences(app) { it.putString(LocalTaskPlanSession.CLAIMS_KEY, org.json.JSONArray(listOf(own, other)).toString()) }
        ChatHistoryStore.delete(app, f.chatId)
        val retained = org.json.JSONArray(WorkspaceStore.preferences(app).getString(LocalTaskPlanSession.CLAIMS_KEY, "[]"))
        assertEquals(1, retained.length()); assertEquals(other, retained.getString(0))
    }
    @Test fun ordinarySingleSendDoesNotQueueAPlanOrHistoryEdit() = onMain {
        val f = Fixture(this)
        assertNull(f.send("What time is it?"))
        assertEquals(0, f.changes); assertTrue(f.messages.isEmpty())
        assertNull(f.session.state); assertTrue(f.existing.isEmpty()); assertTrue(f.clocks.isEmpty())
    }
    @Test fun repeatedDisabledForegroundWithoutAPlanDoesNotPublishChanges() = onMain {
        val f = Fixture(this)
        val revision = f.session.revision
        val changes = f.changes
        repeat(5) { f.session.foreground(f.host, it.toLong() + 1, false, false) }
        assertEquals(revision, f.session.revision)
        assertEquals(changes, f.changes)
        assertNull(f.session.state); assertNull(f.session.activeDispatch)
        assertTrue(f.messages.isEmpty()); assertTrue(f.existing.isEmpty()); assertTrue(f.clocks.isEmpty())
    }
    @Test fun disablingActivePlanCancelsItRejectsLateResultsAndClearsOnlyItsOwnClaims() = onMain {
        val f = Fixture(this)
        assertEquals(true, f.send("Explain boats; tell me one boat name")); f.drive()
        val dispatch = f.existing.single()
        val plan = requireNotNull(f.session.state)
        assertEquals(LocalTaskStatus.RUNNING, plan.tasks[0].status)
        assertEquals(dispatch, f.session.activeDispatch)
        val preferences = WorkspaceStore.preferences(app)
        val claimsBefore = preferences.getString(LocalTaskPlanSession.CLAIMS_KEY, null)
        val own = "${f.chatId}/${plan.id}/${dispatch.taskId}"
        val other = "${UUID.randomUUID()}/${UUID.randomUUID()}/${UUID.randomUUID()}"
        try {
            assertTrue(WorkspaceStore.editPreferences(app) {
                it.putString(LocalTaskPlanSession.CLAIMS_KEY, org.json.JSONArray(listOf(own, other)).toString())
            })
            f.session.foreground(f.host, 2, false, false)
            val retired = requireNotNull(f.session.state)
            assertEquals(plan.id, retired.id); assertTrue(retired.paused)
            assertTrue(retired.tasks.all { it.status == LocalTaskStatus.CANCELLED && it.token == null && !it.retryable })
            assertNull(f.session.activeDispatch)
            val claims = org.json.JSONArray(preferences.getString(LocalTaskPlanSession.CLAIMS_KEY, "[]"))
            assertEquals(1, claims.length()); assertEquals(other, claims.getString(0))
            val revision = f.session.revision
            val changes = f.changes
            f.session.finish(dispatch, LocalTaskOutcome.Answered())
            f.drive(epoch = 3)
            repeat(5) { f.session.foreground(f.host, it.toLong() + 4, false, false) }
            assertEquals(retired, f.session.state)
            assertEquals(revision, f.session.revision); assertEquals(changes, f.changes)
            assertEquals(1, f.existing.size); assertTrue(f.clocks.isEmpty())
            val retained = org.json.JSONArray(preferences.getString(LocalTaskPlanSession.CLAIMS_KEY, "[]"))
            assertEquals(1, retained.length()); assertEquals(other, retained.getString(0))
        } finally {
            WorkspaceStore.editPreferences(app) {
                if (claimsBefore == null) it.remove(LocalTaskPlanSession.CLAIMS_KEY)
                else it.putString(LocalTaskPlanSession.CLAIMS_KEY, claimsBefore)
            }
        }
    }
    @Test fun aNewPlanAfterRetirementStillDispatchesAndCanRetireWithoutRepeatedChanges() = onMain {
        val f = Fixture(this)
        assertEquals(true, f.send("Explain boats; tell me one boat name")); f.drive()
        val oldDispatch = f.existing.single()
        val oldPlan = requireNotNull(f.session.state)
        f.session.foreground(f.host, 2, false, false)
        assertTrue(f.session.state!!.tasks.all { it.status == LocalTaskStatus.CANCELLED })
        assertEquals(true, f.send("Explain stars; tell me one star name"))
        val newPlan = requireNotNull(f.session.state)
        assertNotEquals(oldPlan.id, newPlan.id)
        f.drive(epoch = 3)
        assertEquals(2, f.existing.size)
        val current = f.existing.last()
        assertEquals(newPlan.id, current.planId); assertEquals("Explain stars", current.originalText)
        assertEquals(current, f.session.activeDispatch)
        f.session.finish(oldDispatch, LocalTaskOutcome.Answered())
        assertEquals(current, f.session.activeDispatch)
        assertEquals(LocalTaskStatus.RUNNING, f.session.state!!.tasks[0].status)
        f.session.foreground(f.host, 4, false, false)
        val retired = requireNotNull(f.session.state)
        assertTrue(retired.tasks.all { it.status == LocalTaskStatus.CANCELLED && it.token == null })
        assertNull(f.session.activeDispatch)
        val revision = f.session.revision
        val changes = f.changes
        repeat(5) { f.session.foreground(f.host, it.toLong() + 5, false, false) }
        f.session.finish(current, LocalTaskOutcome.Answered())
        assertEquals(retired, f.session.state)
        assertEquals(revision, f.session.revision); assertEquals(changes, f.changes)
        assertEquals(2, f.existing.size); assertTrue(f.clocks.isEmpty())
    }
}
