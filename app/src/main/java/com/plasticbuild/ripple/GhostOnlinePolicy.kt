package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** An immutable live turn owns its approvals; neither preferences nor restored messages grant them. */
internal class GhostOnlinePolicy private constructor(
    private val ghost: Boolean,
    private val authorizeSearch: suspend (GhostSearchRequest) -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GhostOnlinePolicy> {
        const val INSTRUCTION = "\n\nThis is a Ghost chat. Original photos stay on this device; online photo assistance may use only limited local descriptions. Ripple controls any web lookup: Brave and DuckDuckGo need fresh per-request approval. Do not use provider-owned search, Google or other search engines. Do not claim an online lookup happened without app-returned evidence."
        suspend fun active() = currentCoroutineContext()[Key]?.ghost == true

        suspend fun <T> run(ghost: Boolean, authorizeSearch: suspend (GhostSearchRequest) -> Boolean,
            block: suspend () -> T): T = withContext(GhostOnlinePolicy(ghost, authorizeSearch)) { block() }

        suspend fun requireSearch(context: Context, query: String, preferred: OnlineSource? = null): GhostSearchGrant? =
            currentCoroutineContext()[Key]?.takeIf { it.ghost }?.approveSearch(context, query, preferred)

        suspend fun requireImageSearch(context: Context, query: String, sources: List<OnlineSource>): GhostSearchGrant? =
            currentCoroutineContext()[Key]?.takeIf { it.ghost }?.approveSearch(context, query, null, sources)

        fun allowsSource(source: OnlineSource) = source == OnlineSource.BRAVE || source == OnlineSource.DUCKDUCKGO

        suspend fun providerWebSearch(requested: Boolean) = requested && !active()
    }

    private val approvals = mutableSetOf<String>()
    private val mutex = Mutex()

    private suspend fun approveSearch(context: Context, query: String, preferred: OnlineSource?, selectedSources: List<OnlineSource>? = null) = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (query.isBlank() || query.length > 1024 || query.any(Char::isISOControl))
            throw IOException("Shorten the Ghost search to one query of at most 1,024 characters. Nothing was sent online.")
        if (ChatRoutingSettings.localOnly(context)) throw IOException("Local only is on. Ghost search was not sent online.")
        if (preferred != null && !allowsSource(preferred))
            throw IOException("${preferred.title} is unavailable in Ghost chats. Choose Brave or DuckDuckGo.")
        val sources = selectedSources?.distinct()?.filter { allowsSource(it) && OnlineSourceSettings.allowed(context, it, ghost = true) }
            ?: OnlineSourceSettings.plan(context, preferred, ghost = true)
        if (sources.isEmpty()) throw IOException("Enable Brave or DuckDuckGo for Ghost search. Nothing was sent online.")
        val fingerprint = OnlineSourceSettings.fingerprint(context)
        val key = query + "\u0000" + sources.joinToString { it.name } + "\u0000" + fingerprint
        if (key !in approvals) {
            if (!authorizeSearch(GhostSearchRequest(query, sources)))
                throw IOException("Ghost search was not approved. Nothing was sent to a search engine.")
            currentCoroutineContext().ensureActive()
            if (ChatRoutingSettings.localOnly(context) || OnlineSourceSettings.fingerprint(context) != fingerprint)
                throw IOException("Search settings changed. Approve the current Ghost search again.")
            approvals += key
        }
        GhostSearchGrant(sources.toList(), fingerprint)
    }
}

/** Retrieval uses the exact approved plan, never a newly broadened preference snapshot. */
internal data class GhostSearchGrant(val sources: List<OnlineSource>, val fingerprint: String)

internal data class GhostSearchRequest(val query: String, val sources: List<OnlineSource>, val imageSearch: Boolean = false) {
    init {
        require(query.isNotBlank() && query.length <= 1024 && query.none(Char::isISOControl))
        require(sources.isNotEmpty() && sources.all { GhostOnlinePolicy.allowsSource(it) })
    }
    val disclosure: String get() = "This query will be sent to ${sources.joinToString { it.title }}. " +
        (if (imageSearch) "A public image thumbnail may be downloaded. Search services and thumbnail hosts see your IP address; original photos and chat history are not uploaded. "
        else "Up to two public result pages may be read. These services and pages see your IP address; their policies apply. ") +
        "Ripple does not save this Ghost chat. Allow this request once?"
}
