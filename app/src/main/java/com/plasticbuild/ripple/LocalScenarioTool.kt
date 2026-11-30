// SPDX-License-Identifier: GPL-3.0-or-later
package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

internal object LocalScenarioSettings {
    private const val ENABLED = "build58_local_scenarios_enabled"
    private const val THOROUGH = "build58_local_scenarios_thorough"
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, false)
    fun thorough(context: Context) = prefs(context).getBoolean(THOROUGH, false)
    fun setEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean(ENABLED, value).apply() }
    fun setThorough(context: Context, value: Boolean) { prefs(context).edit().putBoolean(THOROUGH, value).apply() }
}

internal object LocalScenarioTool {
    const val MARKER = "ripple.local-scenario.v1"
    /** Synthetic reports and scenario requests must not be summarized as facts. */
    fun isScenario(message: LumoMessage) = MARKER in message.tools ||
        message.role == "user" && LocalScenarioIntent.requested(message.displayText.orEmpty())

    suspend fun execute(context: Context, provider: ChatProvider, latest: LumoMessage,
        current: () -> Boolean, status: (String) -> Unit,
        modelUsed: suspend (LocalModelExecution) -> Unit): String = withTimeout(90_000) {
        if (!LocalScenarioSettings.enabled(context)) throw IOException("Search Settings for 'Scenario analysis', enable it under Tools in AI chat, then send this request again.")
        if (!provider.isLocal) throw IOException("Choose a Local AI assistant to explore this scenario on your phone.")
        LocalVisionRuntime.userRequest(context) {
            withContext(Dispatchers.Default) {
        if (!LocalScenarioNative.available) throw IOException("This build does not include the Build 58 scenario module.")
        val request = LocalScenarioIntent.parse(latest.displayText.orEmpty())
        val thorough = LocalScenarioSettings.thorough(context)
        val revision = LocalModelManager.selectionRevision.value
        val fusion = LocalFusion.enabled(context)
        val preferred = LocalFusion.preferredProfileId(context)
        val record = ProviderRegistry.resolve(context, provider.key) ?: throw IOException("This assistant was removed.")
        if (!record.enabled || record.kind != ProviderKind.LOCAL) throw IOException("This local assistant is unavailable.")
        ChatRoutingSettings.requireAllowed(context, record)
        // One admitted model identity for all perspectives, never model-per-agent
        // copies, automatic downloads, helper delegation or remote completion.
        val route = if (provider == ChatProvider.LOCAL) LocalModelManager.resolveForTask(context, LocalModelTask.CHAT) else null
        val identity = if (provider != ChatProvider.LOCAL) ImportedLocalModels.identity(context, record.localModelId) else null
        val files = route?.files ?: identity?.let { ImportedLocalModels.files(context, it.id) }
            ?: throw IOException("Install a suitable local model or retry when the phone has enough free memory.")
        fun stillCurrent() = current() && LocalScenarioSettings.enabled(context) &&
            thorough == LocalScenarioSettings.thorough(context) && revision == LocalModelManager.selectionRevision.value &&
            fusion == LocalFusion.enabled(context) && preferred == LocalFusion.preferredProfileId(context)
        suspend fun guard() {
            currentCoroutineContext().ensureActive()
            val actual = ProviderRegistry.resolve(context, provider.key)
            if (!stillCurrent() || actual?.enabled != true || actual.kind != ProviderKind.LOCAL || actual.localModelId != record.localModelId)
                throw IOException("The scenario's assistant or chat changed.")
        }
            guard()
            // Only this explicit turn's attachments are read. OCR is local and
            // inherits the same Stop/lifecycle ticket as all inference passes.
            val prepared = if (latest.attachments.any { it.images.isNotEmpty() }) {
                status("Reading this request's text on your phone...")
                AttachmentTextFallback.prepare(context, listOf(latest)).single()
            } else latest
            guard()
            val seeds = buildList {
                if (request.source.isNotBlank()) add(request.source)
                for (attachment in prepared.attachments) {
                    val text = attachment.text?.takeIf { it.isNotBlank() }
                        ?: throw IOException("This attachment has no readable text. Extract text or OCR it locally first, then attach the text.")
                    add("Attached reference: ${attachment.name}\n$text")
                }
            }.joinToString("\n\n")
            if (seeds.toByteArray(Charsets.UTF_8).size > 32768) throw IOException("Choose up to 32 KiB of reference text. No reference was silently discarded.")
            LocalScenarioCoordinator.run(request.copy(source = seeds), thorough, LocalScenarioNative, ::stillCurrent,
                status = { step, total -> status(if (step == total) "Preparing the scenario report on your phone..." else "Exploring scenario perspective $step of ${total - 1}...") },
                complete = { system, prompt, output ->
                    guard()
                    if (route != null) { LocalModelManager.recordUse(route); modelUsed(LocalModelExecution.builtin(route)) }
                    else modelUsed(LocalModelExecution.imported(requireNotNull(identity)))
                    val reply = AssistantOutputGuard.buffered(system, update = {}) {
                        LocalVisionRuntime.generate(files.modelPath, files.projectorPath, system,
                            listOf(LocalVisionMessage("user", prompt)), maxOutputTokens = output) { }
                    }
                    guard()
                    reply
                })
            }
        }
    }
}
