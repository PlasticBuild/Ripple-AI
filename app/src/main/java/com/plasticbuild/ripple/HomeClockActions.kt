package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import java.util.Collections
import java.util.IdentityHashMap
import java.time.Clock

/** Used synchronously by the explicit Home Send boundary, never by model output or saved turns. */
internal object HomeClockActions {
    const val TOOL = "Clock handoff"

    /** Workspace/theme wrappers can surround the current UI host; never retain it beyond this Send. */
    fun activity(context: Context): Activity? {
        val seen = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
        var current = context
        repeat(16) {
            if (!seen.add(current)) return null
            if (current is Activity) return current as Activity
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }

    fun handoff(context: Context, host: Activity?, provider: ChatProvider,
                binding: ClockRequestBinding, clock: Clock = Clock.systemDefaultZone()): AssistantPhoneLaunchResult =
        handoff(context, host, provider, AssistantPhoneActions.validateClockBinding(binding, clock))

    fun handoff(context: Context, host: Activity?, provider: ChatProvider,
                request: AssistantPhoneActionResult): AssistantPhoneLaunchResult {
        val record = ProviderRegistry.records.value.firstOrNull { it.id == provider.key }
        if (record?.enabled != true || record.kind != ProviderKind.LOCAL)
            return AssistantPhoneLaunchResult(false, "This Local AI connection is unavailable. No Clock request was sent.")
        // Resolve from the conversation's policy context once; isolated/wrapped hosts need not own those preferences.
        val enabled = AssistantPreferences.phoneActionsEnabled(context)
        if (!enabled) return AssistantPhoneLaunchResult(false,
            "Phone actions are off. Enable Phone actions in Settings > Assistant & chat > Phone assistant to send an alarm or timer to Clock.")
        if (request is AssistantPhoneActionResult.Clarify) return AssistantPhoneLaunchResult(false, request.message)
        val action = (request as? AssistantPhoneActionResult.Ready)?.action?.takeIf {
            it is AssistantPhoneAction.Timer || it is AssistantPhoneAction.Alarm || it == AssistantPhoneAction.Alarms
        } ?: return AssistantPhoneLaunchResult(false, "Only an explicit alarm or timer request can be sent here.")
        if (host == null) return AssistantPhoneLaunchResult(false, "Return to Ripple Home and press Send to send this request to Clock.")
        val keyguard = host.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || keyguard.isDeviceLocked || keyguard.isKeyguardLocked)
            return AssistantPhoneLaunchResult(false, "Unlock your phone, return to Ripple Home and press Send to send this Clock request.")
        return AssistantPhoneActions.handoff(host, action, enabled,
            enter = { ExternalActivityGuard.begin(host) }, leave = { ExternalActivityGuard.finish(host, it) },
            start = host::startActivity)
    }
}
