package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal data class OnlineToolInput(val history: List<LumoMessage>, val prompt: String, val summary: String,
    val allowWebSearch: Boolean = true, val reference: String = "",
    val evidence: List<OnlineEvidenceRecord> = emptyList(), val sourceFingerprint: String? = null) {
    fun requireCurrentSources(context: Context) {
        if (sourceFingerprint != null && sourceFingerprint != OnlineSourceSettings.fingerprint(context))
            throw kotlinx.coroutines.CancellationException("Online source settings changed")
    }
    fun forFinal(invocation: AssistantHelpInvocation) = copy(history = invocation.history, prompt = invocation.systemPrompt + reference)
}

/** The caller must pass the provider/online approval gates before entering here. */
internal object AssistantOnlineTools {
    suspend fun prepare(context: Context, original: List<LumoMessage>, invocation: AssistantHelpInvocation,
        authorizeLocation: (suspend (String) -> Boolean)?, status: (String?) -> Unit,
        toolUsed: suspend (String) -> Unit,
        weather: suspend (String, OnlineSource?) -> WeatherContext = { query, source ->
            WeatherAssist.prepare(context, query, source, authorizeLocation, status)
        },
        search: suspend (String, OnlineSource?) -> OnlineSearchReport = { query, source ->
            OnlineSourceSearch.lookup(context, query, source, status)
        },
        nearby: suspend (String, OnlineSource) -> NearbySearchContext = { query, source ->
            NearbySearchAssist.prepare(context, query, source, authorizeLocation, status)
        },
        toolEvent: suspend (ToolEvent) -> Unit = {},
    ): OnlineToolInput {
        if (invocation.provider.isLocal || invocation.phase !in
            setOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.DECISION, AssistantHelpPhase.HELPER))
            return OnlineToolInput(invocation.history, invocation.systemPrompt, "")
        val explicit = OnlineLookupIntent.task(original)
        val source = OnlineLookupIntent.preferredSource(original)
        val ghost = GhostOnlinePolicy.active()
        if (ghost && explicit != null && source != null && !GhostOnlinePolicy.allowsSource(source))
            throw IOException("${source.title} is unavailable in Ghost chats. Choose Brave or DuckDuckGo.")
        if (explicit != null && source != null && !OnlineSourceSettings.allowed(context, source, ghost))
            throw IOException(OnlineSourceSettings.unavailableMessage(source))
        var prompt = invocation.systemPrompt
        val forecast = WeatherAssist.localQuery(original)?.let { query ->
            ToolLifecycle.run(source?.title ?: "Weather", toolEvent) { weather(query, source) }
        }
        currentCoroutineContext().ensureActive()
        if (forecast != null) { prompt += forecast.reference; forecast.tool?.let { toolUsed(it) } }
        val nearbyContext = if (forecast == null && source != null)
            NearbySearchAssist.localQuery(original)?.let { query -> ToolLifecycle.run("Location", toolEvent) { nearby(query, source) } } else null
        currentCoroutineContext().ensureActive()
        if (nearbyContext != null) { prompt += nearbyContext.reference; toolUsed("Location") }
        val lookup = explicit ?: invocation.onlineLookupQuery
        val contextual = lookup?.let { if (ghost) it else OnlineLookupIntent.contextualQuery(original, it) }
        val query = if (forecast?.tool != null) null else forecast?.query ?: nearbyContext?.query ?: contextual ?:
            if (invocation.phase == AssistantHelpPhase.HELPER) CurrentInformationIntent.question(invocation.history) else null
        var summary = ""
        var evidence = emptyList<OnlineEvidenceRecord>()
        var sourceFingerprint: String? = null
        if (query != null) {
            sourceFingerprint = OnlineSourceSettings.fingerprint(context)
            GhostOnlinePolicy.requireSearch(context, query, source)
            val report = ToolLifecycle.run(source?.title ?: "Web search", toolEvent) { search(query, source) }
            currentCoroutineContext().ensureActive()
            report.attempts.map { it.source.title }.distinct().forEach { toolUsed(it) }
            if (source != null && report.attempts.isEmpty())
                throw IOException(OnlineSourceSettings.unavailableMessage(source))
            if (sourceFingerprint != OnlineSourceSettings.fingerprint(context))
                throw kotlinx.coroutines.CancellationException("Online source settings changed")
            summary = report.summary()
            evidence = OnlineEvidence.records(report)
            prompt += OnlineSourceSearch.reference(report, source, query, ghost)
            status("Writing…")
        }
        val history = if (explicit == null) invocation.history else invocation.history.toMutableList().also { items ->
            val latest = items.indexOfLast { it.role == "user" }
            if (latest >= 0) items[latest] = items[latest].copy(text = explicit, displayText = explicit)
        }
        return OnlineToolInput(history, prompt, summary, allowWebSearch = !ghost && source == null && forecast?.tool == null,
            reference = prompt.removePrefix(invocation.systemPrompt), evidence = evidence, sourceFingerprint = sourceFingerprint)
    }
}
