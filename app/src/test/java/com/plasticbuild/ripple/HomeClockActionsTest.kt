package com.plasticbuild.ripple

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.provider.AlarmClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class HomeClockActionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val phrase = "can you please set a 10 minute timer?"
    class Host : Activity(), LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        val launches = mutableListOf<Intent>()
        var failure: RuntimeException? = null
        fun state(value: Lifecycle.State) { registry.currentState = value }
        override fun startActivity(intent: Intent) { failure?.let { throw it }; launches.add(intent) }
    }
    private data class LeaseOwner(val taskId: Int, val component: String)
    private val hostLeaseBaselines = java.util.IdentityHashMap<Host, Map<String, LeaseOwner>>()
    /** Observe only token/host ownership; never reset or clear another fixture's lease. */
    private fun leaseOwners(): Map<String, LeaseOwner> {
        val field = ExternalActivityGuard::class.java.getDeclaredField("leases").apply { isAccessible = true }
        val leases = field.get(ExternalActivityGuard) as Map<*, *>
        return leases.entries.associate { (token, value) ->
            require(token is String && value != null)
            val task = value.javaClass.getDeclaredField("taskId").apply { isAccessible = true }.getInt(value)
            val component = value.javaClass.getDeclaredField("host").apply { isAccessible = true }.get(value) as String
            token to LeaseOwner(task, component)
        }
    }
    private fun createHost(): ActivityController<Host> {
        val before = leaseOwners()
        check(before.isEmpty()) { "An unrelated external-activity lease exists; leave it untouched and fix its owner." }
        return Robolectric.buildActivity(Host::class.java).setup().also { hostLeaseBaselines[it.get()] = before }
    }
    private fun finishHost(controller: ActivityController<Host>) {
        val host = controller.get()
        val before = requireNotNull(hostLeaseBaselines.remove(host))
        val owned = leaseOwners().filter { (token, owner) ->
            token !in before && owner.taskId == host.taskId && owner.component == host.componentName.flattenToString()
        }
        try { host.finish(); controller.pause().stop().destroy() }
        finally {
            // Robolectric can replace Application while this Kotlin object survives;
            // the old Application's lifecycle callback cannot clear the new host.
            owned.keys.forEach { token -> ExternalActivityGuard.finish(host, token) }
            check(leaseOwners() == before) { "Synthetic Home Clock host did not release only its owned leases." }
        }
    }

    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        ForegroundReplyFixture.pin(app)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        ProviderRegistry.refresh(app)
    }
    private fun conversation(context: Context = app) = LumoConversation(context, null, null,
        homeChat = true, provider = ChatProvider.LOCAL,
        completion = ChatCompletionBackend { _, _, _, _, _ -> error("A timer handoff must not run a model or online provider") })
    private fun assertTerminal(owner: LumoConversation, succeeded: Boolean) {
        assertFalse(owner.busy); assertNull(owner.error); assertNull(owner.onlineConsentPending)
        assertFalse(owner.mediaConsentPending); assertEquals(2, owner.messages.size)
        assertEquals(listOf(HomeClockActions.TOOL), owner.messages.last().tools)
        assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
        assertEquals(listOf(ToolPhase.STARTED, if (succeeded) ToolPhase.SUCCEEDED else ToolPhase.FAILED),
            owner.messages.first().request!!.events.map { it.phase })
        assertEquals(owner.messages.last().id, owner.completedReplyId)
    }
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun actualHomeSendHandlesExactReportedPhraseWithoutInferenceAndPreservesStop() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val owner = conversation()
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("local_ai_stopped", true).commit()
        val ids = LocalVisionRuntime::class.java.getDeclaredField("requestIds").apply { isAccessible = true }.get(LocalVisionRuntime) as AtomicLong
        val requestId = ids.get()
        try {
            assertTrue(owner.send(phrase, phoneActionHost = host))
            assertTerminal(owner, true)
            assertEquals(phrase, owner.messages.first().text)
            val intent = host.launches.single()
            assertEquals(AlarmClock.ACTION_SET_TIMER, intent.action)
            assertEquals(600, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
            assertTrue(intent.hasExtra(AlarmClock.EXTRA_SKIP_UI)); assertFalse(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
            assertEquals("Opening Clock to start a timer for 600 seconds. Check Clock to confirm.", owner.messages.last().text)
            assertTrue(app.getSharedPreferences("circle_custom", 0).getBoolean("local_ai_stopped", false))
            assertEquals(requestId, ids.get())
            assertTrue(owner.stagedAttachments.isEmpty()); assertEquals(1, owner.submitted)
        } finally { owner.close(); finishHost(controller) }
    }

    @Test fun completedHomeTimerCannotReplayOnRetryRestoreOrStart() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val owner = conversation(); val restored = conversation()
        try {
            assertTrue(owner.send(phrase, phoneActionHost = host)); assertTerminal(owner, true)
            val messages = owner.messages.toList()
            owner.retry(); owner.retry(explicitOnline = true); owner.start()
            assertEquals(messages, owner.messages.toList()); assertEquals(1, host.launches.size)
            restored.restore(messages, phrase); restored.start(); restored.retry()
            assertEquals(messages, restored.messages.toList()); assertFalse(restored.busy)
            assertEquals(1, host.launches.size)
        } finally { owner.close(); restored.close(); finishHost(controller) }
    }

    @Test fun disabledMissingDurationAndAbsentForegroundAreTerminalWithoutFallbackOrRetry() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        try {
            AssistantPreferences.setPhoneActionsEnabled(app, false)
            val disabled = conversation()
            try {
                assertTrue(disabled.send(phrase, phoneActionHost = host)); assertTerminal(disabled, false)
                assertTrue(disabled.messages.last().text.contains("Settings > Assistant & chat > Phone assistant"))
                disabled.retry(); assertTrue(host.launches.isEmpty())
            } finally { disabled.close() }
            AssistantPreferences.setPhoneActionsEnabled(app, true)
            val missing = conversation(); val headless = conversation()
            try {
                assertTrue(missing.send("Set a timer", phoneActionHost = host)); assertTerminal(missing, false)
                assertTrue(missing.messages.last().text.contains("How long"))
                assertTrue(headless.send(phrase)); assertTerminal(headless, false)
                assertTrue(headless.messages.last().text.contains("Return to Ripple Home"))
                missing.retry(); headless.retry(); assertTrue(host.launches.isEmpty())
            } finally { missing.close(); headless.close() }
        } finally { finishHost(controller) }
    }

    @Test fun lockedBackgroundAndUnavailableClockCannotStartATimer() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        try {
            val locked = conversation()
            try {
                shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
                assertTrue(locked.send(phrase, phoneActionHost = host)); assertTerminal(locked, false)
                assertTrue(locked.messages.last().text.contains("Unlock")); assertTrue(host.launches.isEmpty())
            } finally { locked.close(); shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false) }
            host.state(Lifecycle.State.STARTED)
            val background = conversation()
            try { assertTrue(background.send(phrase, phoneActionHost = host)); assertTerminal(background, false); assertTrue(host.launches.isEmpty()) }
            finally { background.close() }
            host.state(Lifecycle.State.RESUMED)
            for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
                host.failure = failure
                val missing = conversation()
                try {
                    assertTrue(missing.send(phrase, phoneActionHost = host)); assertTerminal(missing, false)
                    assertFalse(missing.messages.last().text.startsWith("Opening Clock to start")); assertTrue(host.launches.isEmpty())
                    missing.retry(); assertTrue(host.launches.isEmpty())
                } finally { missing.close() }
            }
        } finally { finishHost(controller) }
    }

    @Test fun conversationPolicyContextControlsPhoneActionsInsteadOfHostPreferences() = onMain {
        val isolated = app.getSharedPreferences("timer-isolated", 0)
        val policy = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = if (name == "circle_custom") isolated else super.getSharedPreferences(name, mode)
        }
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        AssistantPreferences.setPhoneActionsEnabled(app, false)
        AssistantPreferences.setPhoneActionsEnabled(policy, true)
        val owner = conversation(policy)
        try {
            assertTrue(owner.send(phrase, phoneActionHost = host)); assertTerminal(owner, true)
            assertEquals(1, host.launches.size)
            assertFalse(AssistantPreferences.phoneActionsEnabled(host))
            assertTrue(AssistantPreferences.phoneActionsEnabled(policy))
        } finally { owner.close(); finishHost(controller); isolated.edit().clear().commit() }
    }

    @Test fun selectedReferenceAttachmentsAssistantModeAndNonHomeTurnsNeverExecuteTimerCommands() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val captured = mutableListOf<List<LumoMessage>>()
        val backend = ChatCompletionBackend { _, history, _, _, _ -> captured.add(history); "ordinary route fixture" }
        val selected = LumoConversation(app, phrase, null, homeChat = true, provider = ChatProvider.LOCAL,
            selectedTextSearch = true, completion = backend)
        val assistant = LumoConversation(app, null, null, homeChat = true, assistantMode = true, provider = ChatProvider.LOCAL, completion = backend)
        val independent = LumoConversation(app, null, null, provider = ChatProvider.LOCAL, completion = backend)
        val attached = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, completion = backend)
        val online = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO, completion = backend)
        val owners = listOf(selected, assistant, independent, attached, online)
        try {
            attached.stagedAttachments.add(LumoAttachment("selected.txt", text = phrase))
            for (owner in owners) {
                assertTrue(owner.send(phrase, explicitOnline = true, phoneActionHost = host))
                withTimeout(10_000) { while (owner.busy) delay(1) }
                assertTrue(host.launches.isEmpty()); assertNull(owner.error)
                assertFalse(owner.messages.last().tools.contains(HomeClockActions.TOOL))
            }
            assertEquals(5, captured.size)
            assertTrue(selected.messages.first().selectedTextReference)
            assertEquals(phrase, attached.messages.first().attachments.single().text)
        } finally { owners.forEach { it.close() }; finishHost(controller) }
    }


    @Test fun naturalHomeAlarmUsesOriginalTimeAndCannotReplayOnRetry() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val owner = conversation()
        try {
            val text = "wake me up at seven thirty in the morning"
            assertTrue(owner.send(text, phoneActionHost = host)); assertTerminal(owner, true)
            assertEquals(text, owner.messages.first().text)
            val intent = host.launches.single()
            assertEquals(AlarmClock.ACTION_SET_ALARM, intent.action)
            assertEquals(7, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1)); assertEquals(30, intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
            assertFalse(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true)); assertFalse(intent.hasExtra(AlarmClock.EXTRA_DAYS))
            assertEquals("Opening Clock: Alarm at 07:30. Check the details there.", owner.messages.last().text)
            owner.retry(); owner.start(); assertEquals(1, host.launches.size); assertEquals(2, owner.messages.size)
        } finally { owner.close(); finishHost(controller) }
    }

    @Test fun ambiguousHomeAlarmIsTerminalAndNeverGuessesMorningOrEvening() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val owner = conversation()
        try {
            assertTrue(owner.send("set me an alarm for 7", phoneActionHost = host)); assertTerminal(owner, false)
            assertTrue(owner.messages.last().text.contains("am or pm")); assertTrue(host.launches.isEmpty())
            owner.retry(); assertTrue(host.launches.isEmpty()); assertEquals(2, owner.messages.size)
        } finally { owner.close(); finishHost(controller) }
    }


    @Test fun boundHomeAlarmRevalidatesBeforeHandoffAndNeverRollsAnExpiredDate() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        try {
            val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
            val bound = requireNotNull(AssistantPhoneActions.bindClockRequest("set alarm for 7 pm tonight", anchor))
            val expired = Clock.fixed(Instant.parse("2026-06-01T20:00:00Z"), ZoneId.of("UTC"))
            assertFalse(HomeClockActions.handoff(app, host, ChatProvider.LOCAL, bound, expired).opened)
            assertTrue(host.launches.isEmpty())
            assertTrue(HomeClockActions.handoff(app, host, ChatProvider.LOCAL, bound, anchor).opened)
            assertEquals(19, host.launches.single().getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertFalse(host.launches.single().hasExtra(AlarmClock.EXTRA_DAYS))
        } finally { finishHost(controller) }
    }

    @Test fun fullChatDoesNotLaunchAndForegroundWrapperLookupIsBounded() = onMain {
        val controller = createHost()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val owner = conversation()
        try {
            repeat(79) { owner.messages.add(LumoMessage("assistant", "Existing synthetic message $it")) }
            assertFalse(owner.send(phrase, phoneActionHost = host)); assertTrue(host.launches.isEmpty())
            assertTrue(owner.error!!.contains("full")); assertEquals(79, owner.messages.size)
            assertSame(host, HomeClockActions.activity(ContextWrapper(ContextWrapper(host))))
            assertNull(HomeClockActions.activity(app))
            val cycle = object : ContextWrapper(app) { override fun getBaseContext(): Context = this }
            assertNull(HomeClockActions.activity(cycle))
            var deep: Context = host
            repeat(17) { deep = ContextWrapper(deep) }
            assertNull(HomeClockActions.activity(deep))
        } finally { owner.close(); finishHost(controller) }
    }
}
