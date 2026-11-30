package com.plasticbuild.ripple

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class AssistantCalendarRequestTest {
    private val clock = Clock.fixed(Instant.parse("2026-10-10T17:00:00Z"), ZoneId.of("America/Los_Angeles"))
    private fun ready(value: String, at: Clock = clock) = (AssistantCalendarRequest.parse(value, at) as AssistantCalendarRequest.Decision.Ready).draft

    @Test fun threeDaysWithoutDetailsAsksForTimeRatherThanInventingOrEchoingToolInstructions() {
        val result = AssistantCalendarRequest.parse("Can you add an appointment to my calendar in 3 days?", clock) as AssistantCalendarRequest.Decision.Clarify
        assertTrue(result.message.contains("what time on 2026-10-13"))
        assertTrue(result.message.contains("what time")); assertTrue(result.message.contains("called"))
        assertFalse(result.message.contains("PDF")); assertFalse(result.message.contains("ripple_help"))
    }
    @Test fun actualUserTitleAndExactStartDurationAreBoundToCurrentSendZone() {
        val draft = ready("Please add an appointment called Dentist to my calendar in 3 days at 2 pm for 30 minutes")
        assertEquals("Dentist", draft.title); assertEquals("2026-10-13", draft.date)
        assertEquals("America/Los_Angeles", draft.zoneId)
        assertEquals(Instant.parse("2026-10-13T21:00:00Z").toEpochMilli(), draft.beginMillis)
        assertEquals(30 * 60_000L, draft.endMillis - draft.beginMillis)
        assertTrue(AssistantCalendarRequest.valid(draft, clock))
    }
    @Test fun spokenRelativeDaysAndTitleBeforeAppointmentRemainExplicit() {
        val draft = ready("I want you to schedule a dentist appointment in three days at 14:30 for 1 hour")
        assertEquals("dentist", draft.title); assertEquals("2026-10-13", draft.date)
        assertEquals(60 * 60_000L, draft.endMillis - draft.beginMillis)
    }
    @Test fun absoluteDateAndQuotedTitleArePreservedWithoutReadingHistory() {
        val draft = ready("Create an event named \"Dr. İpek visit\" on 2026-10-14 at 09:15 for 45 minutes")
        assertEquals("Dr. İpek visit", draft.title); assertEquals("2026-10-14", draft.date)
    }
    @Test fun noTitleNoDurationOrAmbiguousTimeNeverProducesAReadyAction() {
        listOf("add an appointment in 3 days at 2 pm for 30 minutes",
            "add an appointment called Dentist in 3 days at 2 pm",
            "add an appointment called Dentist in 3 days at 2 for 30 minutes",
            "add an appointment called Dentist in 3 days at 25:00 for 30 minutes",
            "add an appointment called Dentist in 3 days at 14:30 for 0 minutes",
            "add an appointment called Dentist in 367 days at 14:30 for 30 minutes").forEach {
            assertTrue(it, AssistantCalendarRequest.parse(it, clock) is AssistantCalendarRequest.Decision.Clarify)
        }
    }
    @Test fun quotedConditionalNegativeAndExplanationTextCannotAuthorizeCalendar() {
        listOf("\"add an appointment called Dentist in 3 days at 2 pm for 30 minutes\"",
            "Do not add an appointment in 3 days", "If I ask, add an appointment in 3 days",
            "Explain how to add an appointment in 3 days", "Translate: add an appointment in 3 days",
            "My document says add an appointment in 3 days").forEach { assertNull(it, AssistantCalendarRequest.parse(it, clock)) }
    }
    @Test fun multipleActionsAndUnrecognizedTailsCannotExecutePartialRequest() {
        listOf("add an appointment called Dentist in 3 days at 2 pm for 30 minutes then call 1234567",
            "add an appointment called Dentist in 3 days at 2 pm for 30 minutes and send a message",
            "add an appointment called Dentist in 3 days at 2 pm for 30 minutes every week").forEach {
            assertTrue(it, AssistantCalendarRequest.parse(it, clock) is AssistantCalendarRequest.Decision.Clarify)
        }
    }
    @Test fun daylightSavingGapAndRepeatedHourAreNotGuessed() {
        val prior = Clock.fixed(Instant.parse("2026-01-01T17:00:00Z"), clock.zone)
        listOf("2026-03-08 at 02:30", "2026-11-01 at 01:30").forEach {
            val result = AssistantCalendarRequest.parse("add an appointment called Dentist on $it for 30 minutes", prior) as AssistantCalendarRequest.Decision.Clarify
            assertTrue(result.message.contains("skipped or repeated"))
        }
    }
    @Test fun pastRequestsAndExpiredOrChangedZoneBindingsRefuse() {
        assertTrue(AssistantCalendarRequest.parse("add an appointment called Dentist today at 09:00 for 30 minutes", clock) is AssistantCalendarRequest.Decision.Clarify)
        val draft = ready("add an appointment called Dentist in 3 days at 2 pm for 30 minutes")
        assertFalse(AssistantCalendarRequest.valid(draft, Clock.fixed(Instant.ofEpochMilli(draft.beginMillis), clock.zone)))
        assertFalse(AssistantCalendarRequest.valid(draft, Clock.fixed(clock.instant(), ZoneId.of("UTC"))))
        assertFalse(AssistantCalendarRequest.valid(draft.copy(date = "2026-10-12"), clock))
        assertFalse(AssistantCalendarRequest.valid(draft.copy(endMillis = draft.beginMillis), clock))
    }
    @Test fun parserNeverReturnsAnActionForControlOrOversizedInput() {
        assertNull(AssistantCalendarRequest.parse("add an appointment\ncalled Dentist in 3 days", clock))
        assertNull(AssistantCalendarRequest.parse("add an appointment " + "x".repeat(500), clock))
    }
}
