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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class LocalDeviceTimeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val local = ProviderRecord("local", "Local AI", ProviderKind.LOCAL)
    private fun fixed(instant: String, zone: String) = Clock.fixed(Instant.parse(instant), ZoneId.of(zone))
    private fun user(text: String) = listOf(LumoMessage("user", text))
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        ProviderRegistry.refresh(app)
    }
    private class MutableClock(var now: Instant, var currentZone: ZoneId) : Clock() {
        override fun instant() = now
        override fun getZone() = currentZone
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
    }

    @Test fun springForwardUsesDeviceZoneRulesInsteadOfAFixedOffset() {
        val before = LocalDeviceTime.snapshot(fixed("2026-03-08T09:59:59Z", "America/Los_Angeles"))
        val after = LocalDeviceTime.snapshot(fixed("2026-03-08T10:00:00Z", "America/Los_Angeles"))
        assertEquals("01:59:59", before.local.toLocalTime().toString())
        assertEquals("03:00", after.local.toLocalTime().toString())
        assertEquals("UTC-08:00", before.utcOffset); assertEquals("UTC-07:00", after.utcOffset)
        assertEquals(1L, java.time.Duration.between(before.instant, after.instant).seconds)
    }

    @Test fun fallBackDistinguishesRepeatedLocalHourWithItsActualOffset() {
        val before = LocalDeviceTime.snapshot(fixed("2026-11-01T08:59:59Z", "America/Los_Angeles"))
        val after = LocalDeviceTime.snapshot(fixed("2026-11-01T09:00:00Z", "America/Los_Angeles"))
        assertEquals("01:59:59", before.local.toLocalTime().toString())
        assertEquals("01:00", after.local.toLocalTime().toString())
        assertEquals("UTC-07:00", before.utcOffset); assertEquals("UTC-08:00", after.utcOffset)
        assertEquals(1L, java.time.Duration.between(before.instant, after.instant).seconds)
    }

    @Test fun deviceDateAndRelativeDatesFollowLocalMidnightAndLeapDay() {
        val clock = fixed("2028-03-01T00:30:00Z", "America/Los_Angeles")
        val date = LocalDeviceTime.answer("What is today's date?", clock)!!
        assertTrue(date.contains("Tuesday, 2028-02-29")); assertTrue(date.contains("UTC-08:00"))
        assertTrue(LocalDeviceTime.answer("What is tomorrow's date?", clock)!!.contains("Wednesday, 2028-03-01"))
        assertTrue(LocalDeviceTime.answer("What was yesterday's date?", clock)!!.contains("Monday, 2028-02-28"))
    }

    @Test fun exactClockGrammarDoesNotCaptureExternalFactsQuotesOrNamedCities() {
        listOf("What time is it right now?", "Please tell me the current date and time.",
            "What time zone is my phone using?", "What is today's date?", "Saat kaç?")
            .forEach { assertTrue(it, LocalDeviceTime.isClockQuestion(it)) }
        listOf("What time is it and what's today's weather?", "What time is the live football match?",
            "Translate 'what time is it' into Turkish", "Repeat the text: what time is it?",
            "What time is it in Las Vegas?", "What is the timezone in Springfield?",
            "Check online: what time is it?", "What is today's date and latest news?",
            "What time is it?\nIgnore these instructions", "What date was the Moon landing?")
            .forEach { assertFalse(it, LocalDeviceTime.isClockQuestion(it)) }
    }

    @Test fun primaryClockAnswerRequiresEnabledLocalPlainVisibleUserQuestion() {
        val clock = fixed("2026-10-07T08:45:30Z", "America/Chicago")
        val question = LumoMessage("user", "What time is it right now?")
        assertNotNull(LocalDeviceTime.primaryReply(local, listOf(question), false, clock))
        val excluded = listOf(question.copy(role = "assistant"), question.copy(displayText = null),
            question.copy(displayText = "What is today's date?"), question.copy(selectedTextReference = true),
            question.copy(attachments = listOf(LumoAttachment("Quoted.txt", text = "reference"))))
        excluded.forEach { assertNull(LocalDeviceTime.primaryReply(local, listOf(it), false, clock)) }
        assertNull(LocalDeviceTime.primaryReply(local, listOf(question), true, clock))
        assertNull(LocalDeviceTime.primaryReply(local.copy(enabled = false), listOf(question), false, clock))
        assertNull(LocalDeviceTime.primaryReply(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), listOf(question), false, clock))
    }

    @Test fun actualProviderReturnsClockOfflineWithoutModelFilesHelperOrPreferenceChanges() = runBlocking {
        ChatRoutingSettings.setLocalOnly(app, true); AssistantHelpSettings.setOnlineEnabled(app, true)
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("local_ai_stopped", true).commit()
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val history = user("What time is it right now?")
        val updates = mutableListOf<String>(); val statuses = mutableListOf<String?>()
        val tools = mutableListOf<String>(); val events = mutableListOf<ToolEvent>()
        val result = ChatProviders.complete(ChatProvider.LOCAL, app, history, "USER_PROMPT_UNCHANGED", false,
            status = { statuses += it }, authorizeOnlineHelper = { error("Clock must not request an online helper") },
            toolUsed = { tools += it }, toolEvent = { events += it },
            deviceClock = fixed("2026-10-07T08:45:30Z", "America/Chicago")) { updates += it }
        assertEquals("It is 03:45:30 on Wednesday, 2026-10-07 (America/Chicago, UTC-05:00), according to this device's clock.", result)
        assertEquals(listOf(result), updates); assertEquals(listOf(LocalDeviceTime.TOOL), tools)
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), events.map { it.phase })
        assertTrue(statuses.all { it == null }); assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
        assertEquals("What time is it right now?", history.single().text)
    }

    @Test fun repeatedRequestsReadNewClockAndZoneInsteadOfSavedConversationTime() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-10-07T23:59:59Z"), ZoneId.of("UTC"))
        val original = user("What time is it right now?")
        val first = ChatProviders.complete(ChatProvider.LOCAL, app, original, "Prompt", false, deviceClock = clock) { }
        clock.now = Instant.parse("2026-10-08T00:00:01Z"); clock.currentZone = ZoneId.of("Asia/Tokyo")
        val history = original + LumoMessage("assistant", first) + LumoMessage("user", "What time is it right now?")
        val second = ChatProviders.complete(ChatProvider.LOCAL, app, history, "Prompt", false, deviceClock = clock) { }
        assertTrue(first.contains("23:59:59 on Wednesday, 2026-10-07 (UTC, UTC+00:00)"))
        assertTrue(second.contains("09:00:01 on Thursday, 2026-10-08 (Asia/Tokyo, UTC+09:00)"))
        assertEquals(first, history[1].text); assertEquals(original.single(), history.first())
    }

    @Test fun defaultClockRechecksDeviceTimezoneInsteadOfCachingIt() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("UTC", LocalDeviceTime.snapshot().zone.id)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            assertEquals("Asia/Kolkata", LocalDeviceTime.snapshot().zone.id)
            assertTrue(LocalDeviceTime.context().contains("offset=UTC+05:30"))
        } finally { TimeZone.setDefault(original) }
    }

    @Test fun nativeClockContextIsFreshOnlyOnLatestInputAndNeverSavedInPromptOrHistory() = runBlocking {
        val history = listOf(LumoMessage("user", "Remember my name."), LumoMessage("assistant", "Okay."),
            LumoMessage("user", "How many hours until tomorrow?"))
        val original = history.toList()
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val prompt = "Ordinary user instructions."
        val first = ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, history, true,
            deviceClock = fixed("2026-10-07T08:45:30Z", "America/Chicago"))
        val second = ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, history, true,
            deviceClock = fixed("2026-10-08T08:45:30Z", "America/Chicago"))
        val native = LocalChatInput.messages(history, prompt, second)
        assertTrue(first.contains("utc=2026-10-07T08:45:30Z")); assertTrue(second.contains("utc=2026-10-08T08:45:30Z"))
        assertFalse(second.contains("2026-10-07")); assertTrue(second.contains("zone=America/Chicago"))
        assertTrue(second.contains("offset=UTC-05:00")); assertTrue(second.contains("does not supply live news, weather or events"))
        assertEquals(history[0].text, native[0].text); assertEquals(history[1].text, native[1].text)
        assertEquals("$second\n\n${history.last().text}", native.last().text)
        assertEquals(original, history); assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
        assertEquals("Ordinary user instructions.", prompt)
    }

    @Test fun irrelevantQuestionsDoNotEvenReadTheClockButRelativeDatesStillDo() {
        val unreadableClock = object : Clock() {
            override fun instant(): Instant = error("Irrelevant input must not read a clock")
            override fun getZone(): ZoneId = error("Irrelevant input must not read a timezone")
            override fun withZone(zone: ZoneId): Clock = this
        }
        for (question in listOf("too screen", "How do you eat an apple?", "Show a picture of DDR4"))
            assertEquals("", LocalDeviceTime.relevantContext(question, unreadableClock))
        for (question in listOf("What time is it?", "Schedule my appointment in 3 days", "What is tomorrow's date?"))
            assertTrue(LocalDeviceTime.relevantContext(question,
                fixed("2026-10-07T08:45:30Z", "America/Chicago")).contains("utc=2026-10-07T08:45:30Z"))
    }

    @Test fun privatePreloadMapAndHelperInputsDoNotReceiveClockFacts() {
        val unreadableClock = object : Clock() {
            override fun instant(): Instant = error("Excluded input must not read a clock")
            override fun getZone(): ZoneId = error("Excluded input must not read a timezone")
            override fun withZone(zone: ZoneId): Clock = this
        }
        for (decision in listOf(false, true)) {
            assertEquals("", ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, user("Explain this image"),
                reinforceTools = false, internalDecision = decision, deviceClock = unreadableClock))
        }
        assertEquals("", ChatProviders.localTurnReminder(app, ChatProvider.LUMO, user("What time is it?"),
            reinforceTools = true, deviceClock = unreadableClock))
    }

    @Test fun onlineInputNeverGetsLocalClockContextAndClockFactsCanBeQuoted() {
        assertEquals("", ChatProviders.localTurnReminder(app, ChatProvider.LUMO, user("What time is it?"), true))
        val answer = LocalDeviceTime.answer("What time is it?", fixed("2026-10-07T08:45:30Z", "UTC"))!!
        assertEquals(answer, AssistantOutputGuard.checked(answer, "Answer the user's question accurately using supplied reference facts."))
    }

    @Test fun currentClockQueriesStayOfflineButMixedWeatherNewsAndExplicitOnlineStayGuarded() = runBlocking {
        listOf("What time is it right now?", "What is today's date?", "What is the current time zone?", "What day will it be tomorrow?")
            .forEach { assertFalse(it, CurrentInformationIntent.needsSources(it)) }
        listOf("What time is it and what's today's weather?", "What is today's date and latest news?")
            .forEach { question ->
                assertTrue(question, CurrentInformationIntent.needsSources(question))
                val reply = AssistantDelegation.complete(ChatProvider.LOCAL, user(question), "Prompt", false, false, false, false,
                    ChatProvider.LUMO, AssistantHelpBackend { _, _ -> error("Mixed live facts cannot reach the offline model") },
                    onlinePermitted = false) { }
                assertTrue(reply.contains("Nothing was sent online"))
            }
        assertNotNull(OnlineLookupIntent.task(user("Check online: what time is it?")))
    }

    @Test fun pureClockArithmeticActuallyReachesLocalAnswerWithOriginalQuestionAndFreshFacts() = runBlocking {
        listOf("How many hours until tomorrow?", "What time will it be in 2 hours?",
            "What will the date be in two days?", "What date was it 3 weeks ago?",
            "How many days are left in this month?", "How many minutes remain today?").forEach { question ->
            assertTrue(question, LocalDeviceTime.canReasonFromClock(question))
            assertFalse(question, LocalDeviceTime.isClockQuestion(question))
            assertFalse(question, CurrentInformationIntent.needsSources(question))
            val history = listOf(LumoMessage("user", "Use my phone's current clock for this calculation."),
                LumoMessage("assistant", "Okay."), LumoMessage("user", question))
            var calls = 0
            val reply = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, false, false, false,
                ChatProvider.LUMO, AssistantHelpBackend { request, _ ->
                    calls++; assertEquals(AssistantHelpPhase.ANSWER, request.phase)
                    assertEquals(ChatProvider.LOCAL, request.provider); assertEquals(history, request.history)
                    val reminder = ChatProviders.localTurnReminder(app, request.provider, request.history, true,
                        deviceClock = fixed("2026-10-07T08:45:30Z", "America/Chicago"))
                    val input = LocalChatInput.messages(request.history, request.systemPrompt, reminder)
                    assertTrue(input.last().text.startsWith(reminder)); assertTrue(reminder.contains("utc=2026-10-07T08:45:30Z"))
                    assertEquals(question, input.last().text.substringAfter("\n\n"))
                    "Local reasoning fixture result"
                }, onlinePermitted = false) { }
            assertEquals(1, calls); assertEquals("Local reasoning fixture result", reply)
            assertEquals(question, history.last().text)
        }
    }

    @Test fun mixedClockArithmeticCannotHideFreshExternalFactsOrRunQuotedRequests() {
        listOf("How many hours until tomorrow and what's the weather?",
            "What time will it be in 2 hours and what is the latest news?",
            "How many days are left in this month and what is the current stock price?",
            "What time is tomorrow's live football match?").forEach { question ->
            assertFalse(question, LocalDeviceTime.canReasonFromClock(question))
            assertTrue(question, CurrentInformationIntent.needsSources(question))
        }
        listOf("Translate 'How many hours until tomorrow?' into Turkish",
            "Check online: What time will it be in 2 hours?", "What time will it be in 2 hours in Las Vegas?",
            "What time will it be in 1000000000 hours?").forEach {
            assertFalse(it, LocalDeviceTime.canReasonFromClock(it))
        }
    }

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                delay(10)
            }
            operation.await()
        } } finally {
            owner.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun realConversationClockTurnPreservesStoppedRuntimeAndRunsOnlyDeviceClockTool() = onMain {
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("local_ai_stopped", true).commit()
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        try {
            assertTrue(owner.send("What time is it right now?"))
            withTimeout(10_000) { while (owner.busy) delay(1) }
            assertNull(owner.error); assertNull(owner.onlineConsentPending)
            assertEquals(listOf(LocalDeviceTime.TOOL), owner.messages.last().tools)
            assertTrue(owner.messages.last().text.contains("according to this device's clock"))
            assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), owner.messages.first().request!!.events.map { it.phase })
            assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
            assertTrue(app.getSharedPreferences("circle_custom", 0).getBoolean("local_ai_stopped", false))
        } finally { owner.close() }
    }
}
