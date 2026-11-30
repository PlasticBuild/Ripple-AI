package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** An explicit chat turn owns recovery; idle work and tools do not create this capability. */
internal class AssistantRecoveryOwner(
    val turnId: Long,
    val current: () -> AssistantHelpRecoverySnapshot,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AssistantRecoveryOwner> {
        private val turnIds = AtomicLong()

        suspend fun <T> run(context: Context, ownerCurrent: () -> Boolean, block: suspend () -> T): T {
            val parent = currentCoroutineContext()[Job]
            val turnId = turnIds.incrementAndGet()
            val settings = context.getSharedPreferences("circle_custom", 0)
            val revision = AtomicLong()
            // Runtime pause persistence and initial local-model migration are
            // bookkeeping, not new permission. Stop cancels the owning local
            // ticket; the caller also checks the current paused state.
            val policyKeys = setOf(AssistantHelpSettings.LOCAL_KEY, AssistantHelpSettings.ONLINE_KEY,
                AssistantHelpSettings.ASK_ONLINE_KEY, AssistantHelpSettings.CONSENT_REVISION_KEY,
                AssistantHelpSettings.PROVIDER_KEY, PrivacyProcessingSettings.KEY,
                ChatRoutingSettings.LOCAL_ONLY_KEY, LumoModelSettings.KEY, "lumo_preferred_model",
                LocalAutomaticTaskingPreferences.KEY, AutomaticTaskingAiPreferences.KEY,
                "engine_enabled_Google") + OnlineSourceSettings.keys + OnlineMediaSettings.keys +
                ImageSearchSettings.keys + ImageGenerationSettings.keys
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                // Match AssistantHelpSettings.guard: an explicit Always allow tap
                // may authorize this waiting turn. Tightening still invalidates it.
                if (key == AssistantHelpSettings.ASK_ONLINE_KEY && !AssistantHelpSettings.askBeforeOnline(context))
                    return@OnSharedPreferenceChangeListener
                if (key == null || key in policyKeys) revision.incrementAndGet()
            }
            settings.registerOnSharedPreferenceChangeListener(listener)
            try {
                val owner = AssistantRecoveryOwner(turnId) {
                    val helper = AssistantHelpSettings.onlineProvider(context)
                    val record = ProviderRegistry.records.value.firstOrNull { it.id == helper.key }
                    AssistantHelpRecoverySnapshot(
                        requestId = turnId,
                        policyFingerprint = listOf(revision.get(), WorkspaceStore.state.value.revision,
                            ProviderRegistry.records.value.hashCode(), AssistantHelpSettings.consentRevision(context),
                            LumoModelSettings.revision.value, LumoModelSettings.get(context).id,
                            ChatRoutingSettings.revision.value, ChatRoutingSettings.localOnly(context),
                            AssistantHelpSettings.onlineEnabled(context), helper.key,
                            PrivacyProcessingSettings.enabled(context), OnlineSourceSettings.fingerprint(context),
                            OnlineMediaSettings.mode(context).key, OnlineMediaSettings.askEveryTime(context),
                            ImageSearchSettings.fingerprint(context),
                            ImageGenerationSettings.fingerprint(context)).joinToString(":"),
                        helper = helper,
                        onlineEnabled = AssistantHelpSettings.onlineEnabled(context),
                        onlinePermitted = !ChatRoutingSettings.localOnly(context) && record?.enabled == true &&
                            record.kind != ProviderKind.LOCAL,
                        ownerCurrent = parent?.isActive == true && ownerCurrent(),
                    )
                }
                return withContext(owner) { block() }
            } finally { settings.unregisterOnSharedPreferenceChangeListener(listener) }
        }
    }
}
