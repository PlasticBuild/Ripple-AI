package com.plasticbuild.ripple

import android.os.Looper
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
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantCalendarConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun setup() {
        app.getSharedPreferences("circle_custom", 0).edit().clear()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        ForegroundReplyFixture.pin(app)
        runBlocking { ProviderRegistry.refresh(app) }
    }
    private fun conversation() = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
        completion = ChatCompletionBackend { _, _, _, _, _ -> error("Calendar must bypass every model and online helper") })
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val parent = SupervisorJob(); val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(10_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    @Test fun exactReportedNaturalRequestAsksTimeSynchronouslyWithoutInference() = onMain {
        val owner = conversation()
        try {
            val text = "Can you add an appointment to my calendar in 3 days?"
            assertTrue(owner.send(text)); assertFalse(owner.busy); assertNull(owner.error)
            assertEquals(text, owner.messages.first().text); assertEquals(2, owner.messages.size)
            assertTrue(owner.messages.last().text.contains("what time"))
            assertTrue(owner.messages.last().text.contains("Calendar draft"))
            assertFalse(owner.messages.last().text.contains("PDF"))
            assertEquals(listOf(AssistantCalendarActions.TOOL), owner.messages.last().tools)
            assertNull(owner.onlineConsentPending); assertFalse(owner.mediaConsentPending)
            assertEquals(owner.messages.last().id, owner.completedReplyId)
        } finally { owner.close() }
    }
    @Test fun disabledActionDoesNotFallBackToModelAndCompleteRequestNeedsForegroundHost() = onMain {
        val disabled = conversation(); val headless = conversation()
        try {
            AssistantPreferences.setPhoneActionsEnabled(app, false)
            assertTrue(disabled.send("add an appointment in 3 days"))
            assertTrue(disabled.messages.last().text.contains("Phone actions are off"))
            AssistantPreferences.setPhoneActionsEnabled(app, true)
            assertTrue(headless.send("add an appointment called Dentist in 3 days at 2 pm for 30 minutes"))
            assertTrue(headless.messages.last().text.contains("Return to Ripple Home"))
            assertFalse(headless.messages.last().text.contains("event created"))
        } finally { disabled.close(); headless.close() }
    }
    @Test fun completedCalendarTurnCannotReplayOnRetryRestoreOrStart() = onMain {
        val owner = conversation(); val restored = conversation()
        try {
            assertTrue(owner.send("add an appointment in 3 days"))
            val exact = owner.messages.toList()
            owner.retry(); owner.retry(explicitOnline = true); owner.start()
            assertEquals(exact, owner.messages.toList()); assertFalse(owner.busy)
            restored.restore(exact, ""); restored.start(); restored.retry()
            assertEquals(exact, restored.messages.toList()); assertFalse(restored.busy)
        } finally { owner.close(); restored.close() }
    }
    @Test fun pendingAttachmentCannotSupplyCalendarDetailsAndEditingRequiresNewSend() = onMain {
        val owner = conversation()
        val file = LumoAttachment("private.txt", text = "appointment called Secret in 3 days at 2 pm for 30 minutes")
        try {
            owner.stagedAttachments.add(file)
            assertTrue(owner.send("add an appointment in 3 days"))
            assertTrue(owner.messages.last().text.contains("without an attachment"))
            assertEquals(listOf(file), owner.stagedAttachments.toList())
            assertTrue(LocalMessageEdit.requiresNewAction("add an appointment in 3 days", false))
            assertFalse(LocalMessageEdit.requiresNewAction("add an appointment in 3 days", true))
        } finally { owner.close() }
    }
}
