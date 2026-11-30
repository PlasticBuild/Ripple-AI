package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AssistantPhoneActionsTest {
    private fun action(text: String) = (AssistantPhoneActions.parse(text) as AssistantPhoneActionResult.Ready).action

    @Test fun explicitAlarmTimesPreserveAmPmAndLabels() {
        assertEquals(AssistantPhoneAction.Alarm(7, 30), action("Please set an alarm for 7:30 am."))
        assertEquals(AssistantPhoneAction.Alarm(19, 30), action("set an alarm for 19:30"))
        assertEquals(AssistantPhoneAction.Alarm(0, 30), action("set an alarm for 0:30"))
        assertEquals(AssistantPhoneAction.Alarm(0, 0), action("wake me up at 12 a.m."))
        assertEquals(AssistantPhoneAction.Alarm(12, 0), action("set alarm at 12 pm"))
        assertEquals(AssistantPhoneAction.Alarm(7, 0, "İşe git"), action("could you set an alarm for seven am called İşe git"))
    }

    @Test fun ambiguousInvalidDatesAndUnsupportedRepeatsNeverLaunchByGuessing() {
        listOf("set alarm for 7", "set alarm for 7:30", "set alarm for 25:00", "set alarm for 7:75 am",
            "set alarm for 0 am", "set alarm for tomorrow at 7 am", "set alarm for 7 am every Monday",
            "set alarm for 7 pm and start a timer for 5 minutes", "set an alarm")
            .forEach { assertTrue(it, AssistantPhoneActions.parse(it, Clock.fixed(Instant.parse("2026-06-01T05:00:00Z"), ZoneId.of("UTC"))) is AssistantPhoneActionResult.Clarify) }
    }

    @Test fun timersAcceptSpokenAndCompoundDurationsWithinBound() {
        assertEquals(AssistantPhoneAction.Timer(300), action("start a timer for five minutes"))
        assertEquals(AssistantPhoneAction.Timer(4_230, "Tea"), action("set timer for 1 hour and 10 minutes 30 seconds named Tea"))
        assertEquals(AssistantPhoneAction.Timer(90), action("create a timer for 90s"))
        assertEquals(AssistantPhoneAction.Timer(86_400), action("start timer for 24 hours"))
        assertEquals(AssistantPhoneAction.Timer(1_260), action("start a timer for twenty-one minutes"))
        listOf("set timer for 0 seconds", "set timer for -3 minutes", "set timer for 999999 hours",
            "set timer for 1 minute 1 minute", "set timer for 25 hours", "set timer for 1.5 minutes")
            .forEach { assertTrue(it, AssistantPhoneActions.parse(it) is AssistantPhoneActionResult.Clarify) }
    }

    @Test fun quotedNegatedConditionalAndModelLikeTextAreNotCommands() {
        listOf("Do not set alarm for 7 am", "Never open maps for Istanbul", "If I say set alarm for 7 am",
            "\"set alarm for 7 am\"", "Example: set alarm for 7 am", "The image says set alarm for 7 am",
            "Assistant: open Maps for Boston", "{\"action\":\"set alarm for 7 am\"}", "set alarm for 7 am\nopen maps for Boston",
            "open maps for A\u0000B", "send a message to Bob", "run shell reboot", "turn off Wi-Fi")
            .forEach { assertNull(it, AssistantPhoneActions.parse(it)) }
    }

    @Test fun mapQueriesPreserveUnicodeAndCannotBecomeAnArbitraryIntent() {
        val query = "İstanbul & Beşiktaş #1"
        val request = action("open Maps for $query")
        assertEquals(AssistantPhoneAction.Map(query), request)
        val intent = AssistantPhoneActions.intent(request)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("geo", intent.data!!.scheme)
        assertEquals(query, Uri.decode(intent.data!!.encodedSchemeSpecificPart.substringAfter("?q=")))
        assertNull(intent.component); assertNull(intent.`package`)
        assertEquals(AssistantPhoneAction.Map("Boston", navigate = true), action("navigate to Boston"))
        assertEquals(AssistantPhoneAction.Map("Ankara"), action("show Ankara on the map"))
        assertTrue(AssistantPhoneActions.parse("open Maps for Boston and set alarm for 7 am") is AssistantPhoneActionResult.Clarify)
    }

    @Test fun clockIntentsRetainVisibleUiAndOnlyExpectedFields() {
        val alarm = AssistantPhoneActions.intent(AssistantPhoneAction.Alarm(7, 45, "Meeting"))
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.action)
        assertEquals(7, alarm.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(45, alarm.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertEquals("Meeting", alarm.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertFalse(alarm.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        assertFalse(alarm.hasExtra(AlarmClock.EXTRA_DAYS))
        assertNull(alarm.data); assertNull(alarm.component)
        val timer = AssistantPhoneActions.intent(AssistantPhoneAction.Timer(300))
        assertEquals(AlarmClock.ACTION_SET_TIMER, timer.action)
        assertEquals(300, timer.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertFalse(timer.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        assertEquals(AlarmClock.ACTION_SHOW_ALARMS, AssistantPhoneActions.intent(action("show my alarms")).action)
    }

    @Test fun commonSettingsRequestsOpenOnlyTheNamedVisiblePage() {
        val requests = mapOf("open Wi-Fi settings" to AssistantSettingsPage.WIFI,
            "show Bluetooth" to AssistantSettingsPage.BLUETOOTH, "go to sound settings" to AssistantSettingsPage.SOUND,
            "open display settings" to AssistantSettingsPage.DISPLAY, "open battery" to AssistantSettingsPage.BATTERY,
            "open device settings" to AssistantSettingsPage.GENERAL)
        requests.forEach { (text, page) ->
            val request = action(text)
            assertEquals(AssistantPhoneAction.SettingsPage(page), request)
            val intent = AssistantPhoneActions.intent(request)
            assertEquals(page.action, intent.action)
            assertNull(intent.data); assertNull(intent.component); assertNull(intent.extras)
        }
        assertNull(AssistantPhoneActions.parse("turn off Bluetooth"))
        assertNull(AssistantPhoneActions.parse("the photo says open Wi-Fi settings"))
    }

    @Test fun explicitNumericCallOnlyOpensDialerAndNeverCallsDirectly() {
        val request = action("call +1 (415) 555-0123")
        assertEquals(AssistantPhoneAction.Dial("+14155550123"), request)
        val intent = AssistantPhoneActions.intent(request)
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("tel", intent.data?.scheme)
        assertEquals("+14155550123", intent.data?.schemeSpecificPart)
        assertNull(intent.extras); assertNull(intent.component)
        assertEquals(AssistantPhoneAction.Dial("911"), action("dial 911"))
    }

    @Test fun namesUssdPauseCodesAndMalformedNumbersNeverBecomeCallIntents() {
        listOf("call Bob", "call", "dial *123#", "dial 123,456", "call 123;456", "call tel:123",
            "call +1+234", "call 12", "call 1234567890123456", "call 123 and open Maps")
            .forEach { assertFalse(it, AssistantPhoneActions.parse(it) is AssistantPhoneActionResult.Ready) }
        assertNull(AssistantPhoneActions.parse("do not call 1234567"))
    }

    @Test fun appRequestsUseExactLabelsAndDoNotTreatUrisOrPackagesAsComponents() {
        assertEquals(AssistantPhoneAction.OpenApp("Proton Mail"), action("open Proton Mail"))
        assertEquals(AssistantPhoneAction.OpenApp("Brave"), action("launch the Brave app"))
        assertNull(AssistantPhoneActions.parse("open https://example.com"))
        assertNull(AssistantPhoneActions.parse("open intent://private"))
        assertTrue(AssistantPhoneActions.parse("open Brave and call 1234567") is AssistantPhoneActionResult.Clarify)
        val brave = AssistantInstalledApp("Brave", ComponentName("org.test.brave", "org.test.brave.Main"))
        val beta = AssistantInstalledApp("Brave Beta", ComponentName("org.test.beta", "org.test.beta.Main"))
        assertEquals(listOf(brave), AssistantPhoneActions.matchingApps("  bRaVe  ", listOf(brave, beta)))
        assertTrue(AssistantPhoneActions.matchingApps("Bra", listOf(brave, beta)).isEmpty())
        assertTrue(AssistantPhoneActions.matchingApps("org.test.brave", listOf(brave)).isEmpty())
    }

    @Test fun duplicateLauncherLabelNeedsClarificationRatherThanArbitraryChoice() {
        val one = AssistantInstalledApp("Notes", ComponentName("org.test.one", "org.test.one.Main"))
        val two = AssistantInstalledApp("Notes", ComponentName("org.test.two", "org.test.two.Main"))
        assertEquals(2, AssistantPhoneActions.matchingApps("Notes", listOf(one, two, one)).size)
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        var calls = 0
        try {
            val result = AssistantPhoneActions.handoff(host, AssistantPhoneAction.OpenApp("Notes"), true,
                enter = { calls++; "lease" }, leave = { calls++ }, start = { calls++ }, installedApps = listOf(one, two))
            assertFalse(result.opened); assertTrue(result.message.contains("More than one app")); assertEquals(0, calls)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun uniqueAppHandoffUsesOnlyResolvedLauncherComponent() {
        val entry = AssistantInstalledApp("Brave", ComponentName("org.test.brave", "org.test.brave.Main"))
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val launched = mutableListOf<Intent>()
        try {
            val result = AssistantPhoneActions.handoff(host, AssistantPhoneAction.OpenApp("Brave"), true,
                enter = { "lease" }, leave = {}, start = launched::add, installedApps = listOf(entry))
            assertTrue(result.opened)
            val intent = launched.single()
            assertEquals(Intent.ACTION_MAIN, intent.action)
            assertEquals(setOf(Intent.CATEGORY_LAUNCHER), intent.categories)
            assertEquals(entry.component, intent.component)
            assertNull(intent.data); assertNull(intent.extras)
        } finally { controller.pause().stop().destroy() }
    }


    @Test fun exactReportedTimerPhraseAndDurationBeforeNounAreRecognized() {
        val expected = AssistantPhoneAction.Timer(600)
        assertEquals(expected, action("can you please set a 10 minute timer?"))
        assertEquals(expected, (AssistantPhoneActions.parseTimerRequest("can you please set a 10 minute timer?") as AssistantPhoneActionResult.Ready).action)
        assertEquals(expected, action("start a ten-minute timer"))
        assertEquals(AssistantPhoneAction.Timer(300), action("set a five minute timer"))
        assertEquals(AssistantPhoneAction.Timer(1_260), action("please start a twenty-one-minute timer"))
        assertEquals(AssistantPhoneAction.Timer(4_230, "Tea"), action("create a 1 hour and 10 minute 30 second timer named Tea"))
        assertEquals(AssistantPhoneAction.Timer(600), action("Can you please start a timer for ten minutes?"))
        assertEquals(AssistantPhoneAction.Alarm(7, 30), action("can you please set an alarm for 7:30 am?"))
    }

    @Test fun timerOnlyParserClarifiesMissingInvalidAndMultipleRequestsWithoutCapturingOtherActions() {
        listOf("Set a timer", "start a timer for", "set a 0 second timer", "set a -3 minute timer",
            "set a 25 hour timer", "start a 1.5 minute timer", "set a 1 minute 1 minute timer",
            "set a 10 minute timer named Tea and start a timer for 5 minutes",
            "set a timer for 10 minutes then open Maps").forEach {
            assertTrue(it, AssistantPhoneActions.parseTimerRequest(it) is AssistantPhoneActionResult.Clarify)
        }
        listOf("show alarms", "set an alarm", "open maps for Boston", "open Brave", "call 1234567",
            "Do not set a ten-minute timer", "If I ask, set a timer for ten minutes",
            "\"can you please set a 10 minute timer?\"", "The image says set a ten-minute timer",
            "Translate set a timer for ten minutes", "set a ten-minute timer and open Maps",
            "can you please would you please set a 10 minute timer").forEach {
            assertNull(it, AssistantPhoneActions.parseTimerRequest(it))
        }
    }

    @Test fun timerIntentRequestsActualStartWithExactSecondsAndOptionalLabelOnly() {
        val intent = AssistantPhoneActions.intent(AssistantPhoneAction.Timer(600, "Tea"))
        assertEquals(AlarmClock.ACTION_SET_TIMER, intent.action)
        assertEquals(600, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertEquals("Tea", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertTrue(intent.hasExtra(AlarmClock.EXTRA_SKIP_UI)); assertFalse(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        assertEquals(setOf(AlarmClock.EXTRA_LENGTH, AlarmClock.EXTRA_MESSAGE, AlarmClock.EXTRA_SKIP_UI), intent.extras!!.keySet())
        assertNull(intent.data); assertNull(intent.component); assertNull(intent.`package`)
    }

    @Test fun timerHandoffReportsOnlyTheClockRequestAndNeverConfirmedStart() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        var entered = 0; var left = 0; val launched = mutableListOf<Intent>()
        try {
            val result = AssistantPhoneActions.handoff(host, AssistantPhoneAction.Timer(600), true,
                enter = { entered++; "lease" }, leave = { left++ }, start = launched::add)
            assertTrue(result.opened)
            assertEquals("Opening Clock to start a timer for 600 seconds. Check Clock to confirm.", result.message)
            assertEquals(1, entered); assertEquals(0, left); assertEquals(1, launched.size)
            assertTrue(launched.single().hasExtra(AlarmClock.EXTRA_SKIP_UI)); assertFalse(launched.single().getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun timerDisabledBackgroundMissingHandlerAndSecurityFailureNeverClaimStarted() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        var entered = 0; var left = 0; var started = 0
        try {
            fun request(enabled: Boolean, failure: RuntimeException? = null) = AssistantPhoneActions.handoff(host,
                AssistantPhoneAction.Timer(600), enabled, enter = { entered++; "lease" }, leave = { left++ },
                start = { started++; if (failure != null) throw failure })
            assertFalse(request(false).opened)
            host.state(Lifecycle.State.STARTED); assertFalse(request(true).opened)
            assertEquals(0, entered); assertEquals(0, started); assertEquals(0, left)
            host.state(Lifecycle.State.RESUMED)
            val missing = request(true, ActivityNotFoundException())
            assertFalse(missing.opened); assertEquals("No clock app can open this request.", missing.message)
            val denied = request(true, SecurityException())
            assertFalse(denied.opened); assertTrue(denied.message.contains("No completion was confirmed"))
            assertEquals(2, entered); assertEquals(2, started); assertEquals(2, left)
        } finally { controller.pause().stop().destroy() }
    }


    @Test fun naturalAlarmAndTimerPhrasingPreservesExactRequestedTimesAndDurations() {
        listOf("wake me up at seven thirty in the morning", "could you please set me a seven thirty am alarm?",
            "I need an alarm for 7:30 in the morning", "Would you mind setting an alarm at seven thirty am?")
            .forEach { assertEquals(it, AssistantPhoneAction.Alarm(7, 30), (AssistantPhoneActions.parseClockRequest(it) as AssistantPhoneActionResult.Ready).action) }
        assertEquals(AssistantPhoneAction.Alarm(19, 30), action("give me a seven thirty in the evening alarm"))
        assertEquals(AssistantPhoneAction.Alarm(7, 5), action("set me an alarm for seven oh five am"))
        assertEquals(AssistantPhoneAction.Alarm(12, 0), action("I would like an alarm at noon"))
        assertEquals(AssistantPhoneAction.Alarm(0, 0), action("wake me at midnight"))
        assertEquals(AssistantPhoneAction.Alarms, action("show me my alarms"))
        listOf("give me a ten-minute timer", "I need a ten minute timer", "can I have a ten minute timer?",
            "Would you mind starting a timer for ten minutes?", "set me a timer for ten minutes")
            .forEach { assertEquals(it, AssistantPhoneAction.Timer(600), (AssistantPhoneActions.parseClockRequest(it) as AssistantPhoneActionResult.Ready).action) }
    }

    @Test fun requestedDayMustEqualTheNextFutureOccurrenceClockCanRepresent() {
        fun clock(instant: String) = Clock.fixed(Instant.parse(instant), ZoneId.of("UTC"))
        val early = clock("2026-06-01T05:00:00Z")
        val late = clock("2026-06-01T10:00:00Z")
        val text = "wake me up at seven thirty tomorrow morning"
        assertTrue(AssistantPhoneActions.parseClockRequest(text, early) is AssistantPhoneActionResult.Clarify)
        assertEquals(AssistantPhoneAction.Alarm(7, 30), (AssistantPhoneActions.parseClockRequest(text, late) as AssistantPhoneActionResult.Ready).action)
        assertEquals(AssistantPhoneAction.Alarm(7, 30), (AssistantPhoneActions.parseClockRequest("set an alarm for today at seven thirty am", early) as AssistantPhoneActionResult.Ready).action)
        assertTrue(AssistantPhoneActions.parseClockRequest("set an alarm for today at seven thirty am", late) is AssistantPhoneActionResult.Clarify)
        assertTrue(AssistantPhoneActions.parseClockRequest("wake me at 7:30 am today", clock("2026-06-01T07:30:00Z")) is AssistantPhoneActionResult.Clarify)
        assertEquals(AssistantPhoneAction.Alarm(0, 0), (AssistantPhoneActions.parseClockRequest("set an alarm for tomorrow at midnight", clock("2026-06-01T23:59:00Z")) as AssistantPhoneActionResult.Ready).action)
    }

    @Test fun daylightSavingGapsOverlapsAndUnsupportedDatesNeverBecomeWrongDayAlarms() {
        val spring = Clock.fixed(Instant.parse("2026-03-07T20:00:00Z"), ZoneId.of("America/New_York"))
        val autumn = Clock.fixed(Instant.parse("2026-10-31T20:00:00Z"), ZoneId.of("America/New_York"))
        assertTrue(AssistantPhoneActions.parseClockRequest("wake me tomorrow at 2:30 am", spring) is AssistantPhoneActionResult.Clarify)
        assertTrue(AssistantPhoneActions.parseClockRequest("wake me tomorrow at 1:30 am", autumn) is AssistantPhoneActionResult.Clarify)
        listOf("set an alarm for Friday at 7 am", "set an alarm for 7 am every Monday", "set an alarm for 7 am in Paris",
            "set an alarm for tomorrow at 7 am UTC", "wake me in ten minutes", "set an alarm for today tomorrow at 7 am")
            .forEach { assertTrue(it, AssistantPhoneActions.parseClockRequest(it) is AssistantPhoneActionResult.Clarify) }
    }

    @Test fun naturalClockRequestsStillRejectAmbiguityQuotedNegatedAndCombinedActions() {
        listOf("I need a 7 alarm", "wake me at seven thirty", "set me an alarm for 7", "set an alarm for 7 pm in the morning")
            .forEach { assertTrue(it, AssistantPhoneActions.parseClockRequest(it) is AssistantPhoneActionResult.Clarify) }
        listOf("Do not wake me at seven am", "Never set an alarm for noon", "If I ask, wake me at seven am",
            "The screen says wake me at seven am", "Translate wake me at seven am", "\"I need an alarm at noon\"",
            "set an alarm at noon and start a ten-minute timer", "wake me at seven am named Test then call 1234567")
            .forEach { assertFalse(it, AssistantPhoneActions.parseClockRequest(it) is AssistantPhoneActionResult.Ready) }
        assertNull(AssistantPhoneActions.parseClockRequest("show me the weather"))
        assertNull(AssistantPhoneActions.parseClockRequest("open Maps for Boston"))
    }


    @Test fun tonightStaysTodayAndConflictingDayOrMeridiemNeverGuesses() {
        val early = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        val late = Clock.fixed(Instant.parse("2026-06-01T20:00:00Z"), ZoneId.of("UTC"))
        assertEquals(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(19, 0)), AssistantPhoneActions.parseClockRequest("set alarm for 7 pm tonight", early))
        assertTrue(AssistantPhoneActions.parseClockRequest("set alarm for 7 pm tonight", late) is AssistantPhoneActionResult.Clarify)
        listOf("set alarm for tomorrow at 7 pm tonight", "wake me tonight at seven in the morning", "wake me tomorrow tonight at seven pm")
            .forEach { assertTrue(it, AssistantPhoneActions.parseClockRequest(it, early) is AssistantPhoneActionResult.Clarify) }
    }

    @Test fun leadingDayQualifiersOClockAndWillYouKeepUnambiguousTime() {
        val clock = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        listOf("will you please wake me tomorrow morning at seven", "will you set an alarm for tomorrow morning at seven o’clock",
            "wake me at seven o'clock in the morning", "set me a seven o’clock am alarm")
            .forEach { assertEquals(it, AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(7, 0)), AssistantPhoneActions.parseClockRequest(it, clock)) }
        assertEquals(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Timer(600)), AssistantPhoneActions.parseClockRequest("will you please give me a ten-minute timer?", clock))
        assertTrue(AssistantPhoneActions.parseClockRequest("wake me tomorrow morning at seven pm", clock) is AssistantPhoneActionResult.Clarify)
        assertFalse(AssistantPhoneActions.parseClockRequest("will you please not wake me at seven am", clock) is AssistantPhoneActionResult.Ready)
    }

    @Test fun plannedAlarmBindingsPreserveOriginalDateAcrossMidnightAndExpireRatherThanRoll() {
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        val explicit = requireNotNull(AssistantPhoneActions.bindClockRequest("wake me tomorrow morning at seven", anchor))
        val undated = requireNotNull(AssistantPhoneActions.bindClockRequest("wake me at seven am", anchor))
        assertEquals("2026-06-02", explicit.alarmDate); assertEquals("UTC", explicit.alarmZone)
        assertEquals(explicit, undated)
        val afterMidnight = Clock.fixed(Instant.parse("2026-06-02T00:10:00Z"), ZoneId.of("UTC"))
        assertEquals(explicit.result, AssistantPhoneActions.validateClockBinding(explicit, afterMidnight))
        val expired = Clock.fixed(Instant.parse("2026-06-02T07:00:00Z"), ZoneId.of("UTC"))
        assertTrue(AssistantPhoneActions.validateClockBinding(explicit, expired) is AssistantPhoneActionResult.Clarify)
        assertTrue(AssistantPhoneActions.validateClockBinding(undated, expired) is AssistantPhoneActionResult.Clarify)
        val freshReply = requireNotNull(AssistantPhoneActions.bindClockRequest("wake me at seven am", expired))
        assertEquals("2026-06-03", freshReply.alarmDate)
        assertTrue(AssistantPhoneActions.validateClockBinding(freshReply, expired) is AssistantPhoneActionResult.Ready)
    }

    @Test fun boundAlarmsRejectChangedZoneDstAmbiguityAndMalformedMetadata() {
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        val bound = requireNotNull(AssistantPhoneActions.bindClockRequest("set alarm for 7 pm tonight", anchor))
        assertTrue(AssistantPhoneActions.validateClockBinding(bound, anchor.withZone(ZoneId.of("America/Chicago"))) is AssistantPhoneActionResult.Clarify)
        val dst = Clock.fixed(Instant.parse("2026-11-01T04:00:00Z"), ZoneId.of("America/New_York"))
        assertTrue(requireNotNull(AssistantPhoneActions.bindClockRequest("wake me at 1:30 am", dst)).result is AssistantPhoneActionResult.Clarify)
        assertTrue(AssistantPhoneActions.validateClockBinding(bound.copy(alarmDate = "2026-02-30"), anchor) is AssistantPhoneActionResult.Clarify)
        assertTrue(AssistantPhoneActions.validateClockBinding(bound.copy(alarmZone = "not/a/zone"), anchor) is AssistantPhoneActionResult.Clarify)
        assertTrue(AssistantPhoneActions.validateClockBinding(ClockRequestBinding(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Timer(5)), "2026-06-01", "UTC"), anchor) is AssistantPhoneActionResult.Clarify)
    }

    @Test fun boundedClockBindingCodecRoundTripsWithoutASecondUserTextLedger() {
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        listOf("wake me tomorrow morning at seven", "give me a ten-minute timer named Tea", "show me my alarms", "set an alarm for 7")
            .forEach { text ->
                val binding = requireNotNull(AssistantPhoneActions.bindClockRequest(text, anchor))
                val encoded = AssistantPhoneActions.encodeClockBinding(binding)
                assertEquals(binding, AssistantPhoneActions.decodeClockBinding(encoded))
                val metadata = JSONObject(encoded)
                val keys = metadata.keys().asSequence().toSet()
                assertEquals(1, metadata.get("schema")); assertTrue(metadata.get("schema") is Int)
                assertTrue(metadata.get("kind") is String)
                when (val result = binding.result) {
                    is AssistantPhoneActionResult.Clarify -> {
                        assertEquals(setOf("schema", "kind", "message"), keys)
                        assertEquals("clarify", metadata.get("kind"))
                        assertTrue(metadata.get("message") is String); assertEquals(result.message, metadata.get("message"))
                    }
                    is AssistantPhoneActionResult.Ready -> when (val action = result.action) {
                        is AssistantPhoneAction.Alarm -> {
                            assertEquals(setOf("schema", "kind", "hour", "minute", "label", "date", "zone"), keys)
                            assertEquals("alarm", metadata.get("kind"))
                            assertTrue(metadata.get("hour") is Int); assertEquals(action.hour, metadata.get("hour"))
                            assertTrue(metadata.get("minute") is Int); assertEquals(action.minute, metadata.get("minute"))
                            assertTrue(metadata.get("label") is String); assertEquals(action.label, metadata.get("label"))
                            assertTrue(metadata.get("date") is String); assertEquals(binding.alarmDate, metadata.get("date"))
                            assertTrue(metadata.get("zone") is String); assertEquals(binding.alarmZone, metadata.get("zone"))
                        }
                        is AssistantPhoneAction.Timer -> {
                            assertEquals(setOf("schema", "kind", "seconds", "label"), keys)
                            assertEquals("timer", metadata.get("kind"))
                            assertTrue(metadata.get("seconds") is Int); assertEquals(action.seconds, metadata.get("seconds"))
                            assertTrue(metadata.get("label") is String); assertEquals(action.label, metadata.get("label"))
                        }
                        AssistantPhoneAction.Alarms -> {
                            assertEquals(setOf("schema", "kind"), keys); assertEquals("alarms", metadata.get("kind"))
                        }
                        else -> fail("Only Clock metadata belongs in this codec")
                    }
                }
                assertFalse(metadata.has("text")); assertFalse(metadata.has("originalText")); assertFalse(metadata.has("requestText"))
                assertEquals(binding.result, AssistantPhoneActions.validateClockBinding(requireNotNull(AssistantPhoneActions.decodeClockBinding(encoded)), anchor))
            }
        val valid = AssistantPhoneActions.encodeClockBinding(requireNotNull(AssistantPhoneActions.bindClockRequest("give me a ten-minute timer", anchor)))
        listOf("", "x".repeat(2049), valid + " trailing", valid.replace("600", "600.5"), valid.replace("600", "0"),
            valid.replace("\"schema\":1", "\"schema\":2"), valid.dropLast(1) + ",\"extra\":true}")
            .forEach { assertNull(it, AssistantPhoneActions.decodeClockBinding(it)) }
    }


    @Test fun pendingClockScalarRepliesResolveOnlyTheirUniqueSlotAndPreserveOriginalConstraints() {
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        assertEquals(ClockClarificationSlot.TIME, AssistantPhoneActions.clockClarificationSlot("set an alarm for tomorrow at 7 named Work", anchor))
        val time = requireNotNull(AssistantPhoneActions.resolveClockClarification("set an alarm for tomorrow at 7 named Work", anchor, "7am", anchor))
        assertEquals(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(7, 0, "Work")), time.result)
        assertEquals("2026-06-02", time.alarmDate)
        val late = Clock.fixed(Instant.parse("2026-06-01T20:00:00Z"), ZoneId.of("UTC"))
        val evening = requireNotNull(AssistantPhoneActions.resolveClockClarification("set an alarm for tomorrow at 7", late, "make it 7pm", late))
        assertEquals(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(19, 0)), evening.result)
        assertEquals("2026-06-02", evening.alarmDate)
        assertEquals(ClockClarificationSlot.DURATION, AssistantPhoneActions.clockClarificationSlot("give me a timer named Tea", anchor))
        assertEquals(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Timer(600, "Tea")), requireNotNull(
            AssistantPhoneActions.resolveClockClarification("give me a timer named Tea", anchor, "make it ten minutes", anchor)).result)
        assertTrue(requireNotNull(AssistantPhoneActions.resolveClockClarification("set an alarm for tonight", anchor, "7am", anchor)).result is AssistantPhoneActionResult.Clarify)
    }

    @Test fun scalarClockRepliesKeepOriginalAnchorAcrossMidnightAndCannotEraseUnsupportedConstraints() {
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        val afterMidnight = Clock.fixed(Instant.parse("2026-06-02T00:10:00Z"), ZoneId.of("UTC"))
        val bound = requireNotNull(AssistantPhoneActions.resolveClockClarification("wake me tomorrow at 7", anchor, "7am", afterMidnight))
        assertEquals("2026-06-02", bound.alarmDate)
        assertTrue(bound.result is AssistantPhoneActionResult.Ready)
        val expired = Clock.fixed(Instant.parse("2026-06-02T08:00:00Z"), ZoneId.of("UTC"))
        assertTrue(requireNotNull(AssistantPhoneActions.resolveClockClarification("wake me tomorrow at 7", anchor, "7am", expired)).result is AssistantPhoneActionResult.Clarify)
        listOf("set an alarm for Friday at 7", "wake me at 7 every Monday", "wake me at 7 in Paris", "wake me tomorrow tonight at 7",
            "set a timer for 5 minutes tomorrow", "set an alarm at 7 then call 1234567")
            .forEach { assertNull(it, AssistantPhoneActions.resolveClockClarification(it, anchor, "7am", anchor)) }
        listOf("what is the weather?", "set a new alarm for 7 am", "start a ten minute timer", "7am and call 1234567", "\"7am\"", "do not make it 7am")
            .forEach { assertNull(it, AssistantPhoneActions.resolveClockClarification("wake me at 7", anchor, it, anchor)) }
        assertNull(AssistantPhoneActions.resolveClockClarification("start a ten minute timer", anchor, "five minutes", anchor))
    }


    @Test fun immediateAssistantClockParseRejectsUndatedDstGapsAndOverlaps() {
        val zone = ZoneId.of("America/New_York")
        val overlap = Clock.fixed(Instant.parse("2026-11-01T04:00:00Z"), zone)
        val gap = Clock.fixed(Instant.parse("2026-03-08T05:00:00Z"), zone)
        listOf(AssistantPhoneActions.parseClockRequest("wake me at 1:30 am", overlap),
            AssistantPhoneActions.parse("set an alarm for 1:30 am", overlap),
            AssistantPhoneActions.parseClockRequest("wake me at 2:30 am", gap),
            AssistantPhoneActions.parse("set an alarm for 2:30 am", gap)).forEach { assertTrue(it is AssistantPhoneActionResult.Clarify) }
        assertEquals(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(3, 30)), AssistantPhoneActions.parse("wake me at 3:30 am", gap))
    }

    @Test fun immediateAssistantDispatchRevalidatesBoundDateAndZoneBeforeAnyClockLaunch() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        val bound = requireNotNull(AssistantPhoneActions.bindClockRequest("set an alarm for 7 pm tonight", anchor))
        var entered = 0; var left = 0; val launched = mutableListOf<Intent>()
        try {
            fun dispatch(clock: Clock, enabled: Boolean = true) = AssistantPhoneActions.handoffClockBinding(host, bound, enabled,
                enter = { entered++; "test-bound-clock" }, leave = { left++ }, start = launched::add, clock = clock)
            assertFalse(dispatch(anchor, false).opened)
            assertFalse(dispatch(Clock.fixed(Instant.parse("2026-06-01T20:00:00Z"), anchor.zone)).opened)
            assertFalse(dispatch(anchor.withZone(ZoneId.of("America/Chicago"))).opened)
            assertEquals(0, entered); assertTrue(launched.isEmpty())
            assertTrue(dispatch(anchor).opened)
            assertEquals(1, entered); assertEquals(0, left)
            val intent = launched.single()
            assertEquals(AlarmClock.ACTION_SET_ALARM, intent.action); assertEquals(19, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertFalse(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true)); assertFalse(intent.hasExtra(AlarmClock.EXTRA_DAYS))
        } finally { controller.pause().stop().destroy() }
    }


    @Test fun productionClockEntryRefusesNonSecureKeyguardBeforeAnyIntentOrLease() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        val keyguard = host.getSystemService(KeyguardManager::class.java)
        val anchor = Clock.fixed(Instant.parse("2026-06-01T18:00:00Z"), ZoneId.of("UTC"))
        val binding = requireNotNull(AssistantPhoneActions.bindClockRequest("give me a ten-minute timer", anchor))
        var leaseNotifications = 0
        val observer = ExternalActivityGuard.observeVisibility(Runnable { leaseNotifications++ })
        try {
            shadowOf(keyguard).setIsDeviceLocked(false)
            shadowOf(keyguard).setKeyguardLocked(true)
            assertFalse(keyguard.isDeviceLocked); assertTrue(keyguard.isKeyguardLocked)
            val result = AssistantPhoneActions.launchClockBinding(host, binding, anchor)
            assertFalse(result.opened); assertTrue(result.message.startsWith("Unlock your phone"))
            assertNull(shadowOf(host).nextStartedActivity); assertEquals(0, leaseNotifications)
        } finally {
            observer.close()
            shadowOf(keyguard).setKeyguardLocked(false)
            controller.pause().stop().destroy()
        }
    }

    class Host : Activity(), LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun state(value: Lifecycle.State) { registry.currentState = value }
    }

    @Test fun fakeLaunchReportsOnlyHandoffAndLeavesLeaseUntilHostReturns() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        var entered = 0; var left = 0; val launched = mutableListOf<Intent>()
        try {
            val result = AssistantPhoneActions.handoff(host, AssistantPhoneAction.Alarm(7, 0), true,
                enter = { entered++; "test-lease" }, leave = { left++ }, start = launched::add)
            assertTrue(result.opened); assertTrue(result.message.startsWith("Opening Clock"))
            assertFalse(result.message.contains("alarm set", true))
            assertEquals(1, entered); assertEquals(0, left); assertEquals(1, launched.size)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun disabledOrBackgroundHandoffDoesNotOpenOrAcquireLease() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        var calls = 0
        try {
            fun attempt(enabled: Boolean) = AssistantPhoneActions.handoff(host, AssistantPhoneAction.Alarms, enabled,
                enter = { calls++; "test" }, leave = { calls++ }, start = { calls++ })
            assertFalse(attempt(false).opened)
            host.state(Lifecycle.State.STARTED)
            assertFalse(attempt(true).opened)
            assertEquals(0, calls)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun missingAppReleasesLeaseAndDoesNotClaimSuccess() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get().apply { state(Lifecycle.State.RESUMED) }
        var released: String? = null
        try {
            val result = AssistantPhoneActions.handoff(host, AssistantPhoneAction.Map("Boston"), true,
                enter = { "lease" }, leave = { released = it }, start = { throw ActivityNotFoundException() })
            assertFalse(result.opened); assertTrue(result.message.contains("No map app")); assertEquals("lease", released)
        } finally { controller.pause().stop().destroy() }
    }
}
