package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantCalendarActionsTest {
    class Host : Activity(), LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun state(value: Lifecycle.State) { registry.currentState = value }
    }
    private val app get() = RuntimeEnvironment.getApplication()
    private val clock = Clock.fixed(Instant.parse("2026-10-10T17:00:00Z"), ZoneId.of("America/Los_Angeles"))
    private val request get() = AssistantCalendarRequest.parse("add an appointment called Dentist in 3 days at 2 pm for 30 minutes", clock)!!
    @Before fun unlock() {
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
    }
    @Test fun externalIntentContainsOnlyExplicitTitleStartEndAndHonestDraftReceipt() {
        val owner = Robolectric.buildActivity(Host::class.java).setup()
        owner.get().state(Lifecycle.State.RESUMED)
        val sent = mutableListOf<Intent>(); val left = mutableListOf<String>()
        try {
            val result = AssistantCalendarActions.handoff(owner.get(), request, true, { "owned" }, { left += it }, { sent += it }, clock)
            assertTrue(result.opened); assertEquals(1, sent.size); assertTrue(left.isEmpty())
            val intent = sent.single(); val draft = (request as AssistantCalendarRequest.Decision.Ready).draft
            assertEquals(Intent.ACTION_INSERT, intent.action); assertEquals(CalendarContract.Events.CONTENT_URI, intent.data)
            assertEquals(setOf(CalendarContract.Events.TITLE, CalendarContract.EXTRA_EVENT_BEGIN_TIME, CalendarContract.EXTRA_EVENT_END_TIME), intent.extras!!.keySet())
            assertEquals("Dentist", intent.getStringExtra(CalendarContract.Events.TITLE))
            assertEquals(draft.beginMillis, intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
            assertEquals(draft.endMillis, intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
            assertTrue(result.message.startsWith("Opened a Calendar draft")); assertTrue(result.message.contains("save it in Calendar"))
            assertTrue(result.message.contains("cannot confirm")); assertFalse(result.message.contains("event created"))
        } finally { owner.pause().stop().destroy() }
    }
    @Test fun disabledLockedBackgroundAndExpiredRequestsNeverEnterExternalLease() {
        val owner = Robolectric.buildActivity(Host::class.java).setup(); val host = owner.get()
        var enters = 0; var starts = 0
        fun send(enabled: Boolean = true, at: Clock = clock) = AssistantCalendarActions.handoff(host, request, enabled,
            { enters++; "owned" }, {}, { starts++ }, at)
        try {
            host.state(Lifecycle.State.RESUMED); assertFalse(send(false).opened)
            shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true); assertFalse(send().opened)
            shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
            host.state(Lifecycle.State.STARTED); assertFalse(send().opened)
            host.state(Lifecycle.State.RESUMED); assertFalse(send(at = Clock.fixed(Instant.parse("2026-10-14T17:00:00Z"), clock.zone)).opened)
            assertEquals(0, enters); assertEquals(0, starts)
        } finally { owner.pause().stop().destroy() }
    }
    @Test fun failedLaunchReleasesOnlyItsOwnExternalLeaseAndNeverClaimsSaved() {
        val owner = Robolectric.buildActivity(Host::class.java).setup(); owner.get().state(Lifecycle.State.RESUMED)
        val left = mutableListOf<String>()
        try {
            val result = AssistantCalendarActions.handoff(owner.get(), request, true, { "owned" }, { left += it }, { throw ActivityNotFoundException() }, clock)
            assertFalse(result.opened); assertEquals(listOf("owned"), left); assertTrue(result.message.contains("No event was confirmed saved"))
        } finally { owner.pause().stop().destroy() }
    }
    @Test fun missingDetailsStayAppOwnedWithoutModelOrLaunch() {
        val owner = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val missing = AssistantCalendarRequest.parse("add an appointment in 3 days", clock)!!
            val result = AssistantCalendarActions.handoff(owner.get(), missing, true, { error("No lease") }, {}, { error("No launch") }, clock)
            assertFalse(result.opened); assertTrue(result.message.contains("what time"))
        } finally { owner.pause().stop().destroy() }
    }
}
