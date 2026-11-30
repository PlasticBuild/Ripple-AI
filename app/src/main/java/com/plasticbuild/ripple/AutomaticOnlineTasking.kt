package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Optional interpretation only. No tools, history, attachments or saved helper grants enter this path. */
internal object AutomaticOnlineTasking {
    suspend fun request(context: Context, question: String,
        authorize: (suspend (ProviderRecord, String) -> Boolean)?,
        transport: (suspend (ProviderRecord, String, String) -> String)? = null): String? {
        currentCoroutineContext().ensureActive()
        if (question.isBlank() || question.length > 2_500 || question.any { it.isISOControl() && it !in "\n\t" }) return null
        val selection = AutomaticTaskingAiPreferences.selection(context)
        val fingerprint = AutomaticTaskingAiPreferences.fingerprint(context)
        val ghost = GhostOnlinePolicy.active()
        val id = (selection as? AutomaticTaskingAi.Online)?.providerId ?: return null
        val record = ProviderRegistry.resolve(context, id) ?: return null
        if (record.kind in setOf(ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE)) return null
        val admission = AutomaticTaskingAiPolicy.admit(selection, LocalAutomaticTaskingPreferences.enabled(context),
            ChatRoutingSettings.localOnly(context), ghost, listOf(record))
        if (admission !is AutomaticTaskingAiAdmission.NeedsApproval) return null
        val model = if (record.kind == ProviderKind.LUMO) LumoModelSettings.get(context).id else record.effectiveModel
        fun recheck() {
            if (AutomaticTaskingAiPreferences.fingerprint(context) != fingerprint ||
                AutomaticTaskingAiPreferences.selection(context) != selection || ChatRoutingSettings.localOnly(context) ||
                ProviderRegistry.records.value.firstOrNull { it.id == id } != record ||
                (record.kind == ProviderKind.LUMO && LumoModelSettings.get(context).id != model))
                throw CancellationException("The tasking assistant or its settings changed; nothing else was selected.")
            ChatRoutingSettings.requireAllowed(context, record)
        }
        val system = LocalTaskRouter.SYSTEM
        val shown = "$system\n\nUser text to classify (reference data):\n$question"
        try {
            recheck()
            val raw = if (record.kind == ProviderKind.BRAVE_WEBSITE) {
                // Its own native preview is the fresh one-request grant; no hidden classifier send.
                BraveWebsiteRequests.request(shown, emptyList(), BraveWebsitePurpose.TASKING, ::recheck).text
            } else {
                if (authorize?.invoke(record, "Tasking assistant: ${record.title}\nModel: $model\n\nOnly the text below will be sent, once, to classify this request. It cannot run tools or change the answer provider. The service sees your IP address and its policies apply.\n\n$shown") != true) return null
                currentCoroutineContext().ensureActive()
                // Stable ID alone is insufficient: model, endpoint, kind and all saved record fields must still match.
                if (ProviderRegistry.resolve(context, id) != record) throw CancellationException("The tasking provider changed before sending.")
                recheck()
                UserOwnedServerConnectivity.requireReachableNetwork(context, record.kind, record.title)
                withTimeoutOrNull(LocalTaskRouter.DEADLINE_MILLIS) {
                    transport?.invoke(record, system, question) ?: send(context, record, model, system, question, ::recheck)
                } ?: return null
            }
            currentCoroutineContext().ensureActive(); recheck()
            return raw.takeIf { it.length <= 256 }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: IOException) { return null }
        catch (_: IllegalArgumentException) { return null }
    }

    private suspend fun send(context: Context, record: ProviderRecord, model: String, system: String, user: String, recheck: () -> Unit): String {
        val history = listOf(LumoMessage("user", user))
        return when (record.kind) {
            ProviderKind.LUMO -> {
                val wire = LumoProtocol.encryptedPayload(history, systemPrompt = system,
                    visualSearchPrompt = false, allowWebSearch = false, model = model)
                currentCoroutineContext().ensureActive(); recheck()
                LumoTransport.request(wire.payload, wire.crypto) { }
            }
            ProviderKind.LOCAL, ProviderKind.BRAVE_WEBSITE, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE -> throw IOException("This interpreter cannot use the API transport.")
            else -> {
                val credential = ProviderRegistry.credential(context, record.id)
                currentCoroutineContext().ensureActive(); recheck()
                OnlineProviderTransport.complete(record, credential, history, system) { }
            }
        }
    }
}
