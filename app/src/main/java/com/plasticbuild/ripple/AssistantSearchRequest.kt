package com.plasticbuild.ripple

import android.content.Context
import java.net.URLEncoder
import java.util.Locale

/** Only the latest explicit user submission belongs here, never OCR, history, or model output. */
internal data class AssistantSearchRequest(val query: String, val target: String? = null) {
    companion object {
        const val MAX_QUERY_LENGTH = 1024
        private val polite = Regex("^(?:please|can you|could you|would you)\\s+", RegexOption.IGNORE_CASE)
        private val named = Regex("^search\\s+(local ai|google|lumo|brave ai|ask brave|brave)\\s+for\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val general = Regex("^(?:search(?: the web)? for|look up)\\s+(.+)$", RegexOption.IGNORE_CASE)
        fun parse(text: String): AssistantSearchRequest? {
            if (text.length !in 1..(MAX_QUERY_LENGTH + 80) || text.any(Char::isISOControl)) return null
            val command = polite.replaceFirst(text.trim(), "")
            named.matchEntire(command)?.let {
                val target = when (it.groupValues[1].lowercase(Locale.ROOT)) { "local ai" -> "local"; "brave ai", "ask brave", "brave" -> "ask_brave"; else -> it.groupValues[1].lowercase(Locale.ROOT) }
                return it.groupValues[2].trim().takeIf(::validQuery)?.let { query -> AssistantSearchRequest(query, target) }
            }
            return general.matchEntire(command)?.groupValues?.get(1)?.trim()?.takeIf(::validQuery)?.let { AssistantSearchRequest(it) }
        }
        fun forHandoff(text: String, history: List<LumoMessage>, preferExplicitDestination: Boolean = false): AssistantSearchRequest? {
            val submitted = history + LumoMessage("user", text)
            val parsed = parse(text)
            // A spoken standalone named destination can open directly. Keep
            // follow-ups in the conversation so the helper can use their context.
            if (preferExplicitDestination && parsed?.target != null &&
                !OnlineLookupIntent.isContextual(parsed.query, submitted)) return parsed
            // Preserve the visible online command for the consented app-owned
            // search path. Stripping "look up" into a local question used to
            // make the same request behave differently in phone assistant mode.
            if (OnlineLookupIntent.task(submitted) != null) return null
            // Keep nearby source searches in the foreground location-consent path.
            return parsed.takeUnless { WeatherAssist.localQuery(submitted) != null || NearbySearchAssist.localQuery(submitted) != null }
        }
        fun validQuery(query: String): Boolean = query.isNotBlank() && query.length <= MAX_QUERY_LENGTH && query.none(Char::isISOControl)
    }
}

internal data class AssistantSearchRoute(
    val target: String,
    val query: String,
    val webUrl: String? = null,
    val blockedReason: String? = null,
)

/** Pure policy and URL construction. The caller owns the final foreground handoff. */
internal object AssistantSearchRouting {
    fun resolve(context: Context, request: AssistantSearchRequest): AssistantSearchRoute {
        val target = request.target ?: AssistantPreferences.searchTarget(context)
        val query = request.query.trim()
        if (!AssistantSearchRequest.validQuery(query)) return AssistantSearchRoute(target, query,
            blockedReason = "Enter a search query of 1 to ${AssistantSearchRequest.MAX_QUERY_LENGTH} characters on one line.")
        AssistantPreferences.searchTargetIssue(context, target)?.let {
            return AssistantSearchRoute(target, query, blockedReason = it)
        }
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = when (target) {
            "google" -> "https://www.google.com/search?q=$encoded"
            else -> null // Local keeps the current assistant; online AI destinations get fresh query-only native conversations.
        }
        return AssistantSearchRoute(target, query, webUrl = url)
    }
}
