package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.time.Clock

/** A reviewed external draft, never a Calendar Provider write or confirmation that an event was saved. */
internal object AssistantCalendarActions {
    const val TOOL = "Calendar draft"

    internal fun intent(draft: AssistantCalendarRequest.Draft): Intent = Intent(Intent.ACTION_INSERT)
        .setData(CalendarContract.Events.CONTENT_URI)
        .putExtra(CalendarContract.Events.TITLE, draft.title)
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, draft.beginMillis)
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, draft.endMillis)

    fun launch(host: Activity, request: AssistantCalendarRequest.Decision): AssistantPhoneLaunchResult =
        handoff(host, request, AssistantPreferences.phoneActionsEnabled(host),
            enter = { ExternalActivityGuard.begin(host) }, leave = { ExternalActivityGuard.finish(host, it) }, start = host::startActivity)

    fun home(context: Context, host: Activity?, provider: ChatProvider, request: AssistantCalendarRequest.Decision): AssistantPhoneLaunchResult {
        val record = ProviderRegistry.records.value.firstOrNull { it.id == provider.key }
        if (record?.enabled != true || record.kind != ProviderKind.LOCAL)
            return AssistantPhoneLaunchResult(false, "This Local AI connection is unavailable. No Calendar draft was opened.")
        val enabled = AssistantPreferences.phoneActionsEnabled(context)
        if (!enabled) return disabled()
        if (request is AssistantCalendarRequest.Decision.Clarify) return AssistantPhoneLaunchResult(false, request.message)
        if (host == null) return AssistantPhoneLaunchResult(false, "Return to Ripple Home and press Send to open the Calendar draft.")
        return handoff(host, request, enabled,
            enter = { ExternalActivityGuard.begin(host) }, leave = { ExternalActivityGuard.finish(host, it) }, start = host::startActivity)
    }

    /** Injected launch callback permits tests to inspect the draft without opening Calendar or writing an event. */
    internal fun handoff(host: Activity, request: AssistantCalendarRequest.Decision, enabled: Boolean,
        enter: () -> String, leave: (String) -> Unit, start: (Intent) -> Unit,
        clock: Clock = Clock.systemDefaultZone()): AssistantPhoneLaunchResult {
        if (!enabled) return disabled()
        if (request is AssistantCalendarRequest.Decision.Clarify) return AssistantPhoneLaunchResult(false, request.message)
        if (host.isFinishing || host.isDestroyed || host is LifecycleOwner && !host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            return AssistantPhoneLaunchResult(false, "Return to the assistant and press Send to open the Calendar draft.")
        val keyguard = host.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || keyguard.isDeviceLocked || keyguard.isKeyguardLocked)
            return AssistantPhoneLaunchResult(false, "Unlock your phone, then send the Calendar request again.")
        val draft = (request as AssistantCalendarRequest.Decision.Ready).draft
        if (!AssistantCalendarRequest.valid(draft, clock))
            return AssistantPhoneLaunchResult(false, "The requested date or time zone changed or has passed. Send the Calendar request again.")
        var token: String? = null
        return try {
            token = enter()
            start(intent(draft))
            AssistantPhoneLaunchResult(true, "Opened a Calendar draft for ${draft.title} on ${draft.date}. Review its time and duration, then save it in Calendar. Ripple cannot confirm it was saved.")
        } catch (_: ActivityNotFoundException) {
            token?.let(leave)
            AssistantPhoneLaunchResult(false, "No Calendar app can open this draft. No event was confirmed saved.")
        } catch (_: Exception) {
            token?.let(leave)
            AssistantPhoneLaunchResult(false, "The Calendar draft could not open. No event was confirmed saved.")
        }
    }

    private fun disabled() = AssistantPhoneLaunchResult(false,
        "Phone actions are off. Enable Phone actions in Settings > Assistant & chat > Phone assistant to open a Calendar draft.")
}
