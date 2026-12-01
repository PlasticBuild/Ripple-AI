package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

internal enum class ProviderFailureKind(val title: String, val recovery: String) {
    OFFLINE("Connection unavailable", "Check the connection, then retry the failed request."),
    SIGN_IN_REQUIRED("Sign-in or credential required", "Open this agent's connection settings and sign in or update its key."),
    RATE_LIMITED("Rate limited", "Wait for this agent's limit to reset, then retry. Ripple has not switched agents."),
    ACCESS_DENIED("Access denied", "Check this connection's permissions and model access."),
    TIMED_OUT("Request timed out", "Retry when the model or service is ready. Existing text is preserved."),
    UNSUPPORTED("Unsupported input or model", "Choose a compatible model or remove the unsupported attachment."),
    FAILED("Request failed", "Review the request error, then retry this step or open its connection settings.")
}

/** Classification of an actual error only. A network check is not an authentication test. */
internal object ProviderFailureClassifier {
    fun classify(error: Throwable): ProviderFailureKind? {
        if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) return null
        val chain = generateSequence(error) { it.cause }.take(6).toList()
        val text = chain.joinToString(" ") { it.message.orEmpty().take(2048) }.lowercase(Locale.ROOT)
        return when {
            Regex("(?:\\bhttp\\s*|\\bstatus[=: ]*)(?:429)\\b|\\brate.?limit(?:ed)?\\b|too many requests|quota exceeded").containsMatchIn(text) -> ProviderFailureKind.RATE_LIMITED
            Regex("\\b401\\b|unauthori[sz]ed|sign[ -]?in required|sign in again|session expired|invalid api key|authentication failed|log[ -]?in required").containsMatchIn(text) -> ProviderFailureKind.SIGN_IN_REQUIRED
            Regex("\\b403\\b|access denied|permission denied|forbidden").containsMatchIn(text) -> ProviderFailureKind.ACCESS_DENIED
            chain.any { it is UnknownHostException || it is ConnectException } ||
                text.contains("needs an internet connection") || text.contains("network unavailable") || text.contains("network is unreachable") -> ProviderFailureKind.OFFLINE
            chain.any { it is SocketTimeoutException || it is kotlinx.coroutines.TimeoutCancellationException } ||
                text.contains("timed out") || text.contains("timeout") -> ProviderFailureKind.TIMED_OUT
            Regex("unsupported (?:image|photo|input|model)|does not support (?:images|photos|vision)|image input is not supported|no photo upload control").containsMatchIn(text) -> ProviderFailureKind.UNSUPPORTED
            else -> ProviderFailureKind.FAILED
        }
    }
}

internal enum class ProviderObservationPhase { WORKING, SUCCEEDED, FAILED }
internal data class ProviderObservation(val ticket: Long, val modelKey: String, val phase: ProviderObservationPhase,
    val observedAt: Long, val failure: ProviderFailureKind? = null)

/** Process-local observation, shared by all interfaces. Never stores a prompt, response, URL or credential. */
internal object ProviderHealth {
    private var sequence = 0L
    private val changes = MutableStateFlow<Map<String, ProviderObservation>>(emptyMap())
    val state = changes.asStateFlow()
    @Synchronized fun begin(providerId: String, modelKey: String = ""): Long {
        val ticket = ++sequence
        val recent = changes.value.toMutableMap().apply { remove(providerId) }.entries.toList().takeLast(63).associate { it.toPair() }
        changes.value = recent + (providerId to ProviderObservation(ticket, modelKey.take(160), ProviderObservationPhase.WORKING, System.currentTimeMillis()))
        return ticket
    }
    @Synchronized fun succeed(providerId: String, ticket: Long) = finish(providerId, ticket, null)
    @Synchronized fun fail(providerId: String, ticket: Long, error: Throwable) {
        val kind = ProviderFailureClassifier.classify(error)
        if (kind == null) cancel(providerId, ticket) else finish(providerId, ticket, kind)
    }
    @Synchronized fun cancel(providerId: String, ticket: Long) {
        if (changes.value[providerId]?.ticket == ticket) changes.value = changes.value - providerId
    }
    private fun finish(providerId: String, ticket: Long, kind: ProviderFailureKind?) {
        val old = changes.value[providerId]?.takeIf { it.ticket == ticket } ?: return
        changes.value = changes.value + (providerId to old.copy(phase = if (kind == null) ProviderObservationPhase.SUCCEEDED else ProviderObservationPhase.FAILED,
            observedAt = System.currentTimeMillis(), failure = kind))
    }
    fun summary(observation: ProviderObservation?): String = when (observation?.phase) {
        null -> "No request observed this app session; sign-in state is unverified."
        ProviderObservationPhase.WORKING -> "Request in progress"
        ProviderObservationPhase.SUCCEEDED -> "Last request succeeded; this is not a continuous connection test."
        ProviderObservationPhase.FAILED -> "${observation.failure?.title}. ${observation.failure?.recovery}"
    }
}

internal data class ProviderCapabilityDescription(val photoInput: String, val photoResults: String, val connection: String)
internal object ProviderCapabilities {
    fun describe(record: ProviderRecord): ProviderCapabilityDescription = ProviderCapabilityDescription(
        photoInput = when {
            record.kind == ProviderKind.LOCAL -> "Photo understanding depends on the selected local model and its vision files."
            record.kind == ProviderKind.BRAVE_WEBSITE -> "Visible Brave AI chats support one photo or screen crop under your photo-sharing settings. Ghost keeps original photos on device."
            record.kind == ProviderKind.GOOGLE_WEBSITE -> "Visible Google AI chats support one photo or screen crop under your photo-sharing settings; original photos stay local in Ghost."
            record.kind == ProviderKind.DUCK_WEBSITE -> if (record.vision) "The selected Duck.ai model has a photo upload control for one photo per message." else "The selected Duck.ai model has text input only. Choose a model with a photo upload control to send a photo."
            record.vision -> "Photo input enabled for this connection; model acceptance is checked when sent."
            else -> "Text input only in this connection. No photo is forwarded to another agent automatically."
        },
        photoResults = when (record.kind) {
            ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE, ProviderKind.BRAVE_WEBSITE -> "Website photo results are displayed when returned. Finding photos is separate from understanding an attachment, and a text reply does not prove an image was returned."
            else -> "Finding or displaying web photos is separate from understanding an attached photo; Ripple's enabled photo-search tools supply those results."
        },
        connection = when (record.kind) {
            ProviderKind.LOCAL -> "Local execution; no provider sign-in."
            ProviderKind.LUMO, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE, ProviderKind.BRAVE_WEBSITE -> "Website session; availability follows actual requests, including sign-in and service limits."
            else -> "Configured API connection; a model-list check does not prove photo support."
        },
    )
}
