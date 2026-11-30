package com.plasticbuild.ripple

import android.content.Context
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A model-picker choice never grants new permission to send private chat data. */
internal object ChatRoutingSettings {
    /** Ephemeral permission for one explicitly submitted primary turn, never a helper. */
    internal class ExplicitSend private constructor(private val providerId: String) {
        fun allows(record: ProviderRecord) = record.id == providerId
        fun forPhase(phase: AssistantHelpPhase): ExplicitSend? = takeUnless { phase == AssistantHelpPhase.HELPER }
        companion object { fun forProvider(provider: ChatProvider) = ExplicitSend(provider.key) }
    }
    const val LOCAL_ONLY_KEY = "chat_local_only"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun localOnly(context: Context) = prefs(context).getBoolean(LOCAL_ONLY_KEY, false)
    fun setLocalOnly(context: Context, enabled: Boolean) {
        if (localOnly(context) == enabled) return
        prefs(context).edit().putBoolean(LOCAL_ONLY_KEY, enabled).apply()
        changes.value++
    }
    fun automaticOnlineHelp(context: Context, provider: ChatProvider) = !localOnly(context) &&
        AssistantHelpSettings.onlineEnabled(context)
    fun requireAllowed(context: Context, record: ProviderRecord, explicitSend: ExplicitSend? = null) {
        if (localOnly(context) && record.kind != ProviderKind.LOCAL && explicitSend?.allows(record) != true)
            throw IOException("Local only is on. This online request is ready; press Send to approve this turn.")
    }
    /** A UI hint, not a claim that any configured provider has live search. */
    fun onlineSuggestion(provider: ChatProvider, fusion: Boolean, localOnly: Boolean,
        visibleQuestion: String, failed: Boolean, submittedRequest: ChatRequestState? = null): String? {
        if (!provider.isLocal) return null
        // A paused/failed owned document request needs Retry, not a different AI provider.
        if (submittedRequest?.phase in setOf(RequestPhase.FAILED, RequestPhase.INTERRUPTED) &&
            submittedRequest?.events?.any { it.name == AssistantPdfTools.NAME || it.name == LocalPdfTool.NAME } == true) return null
        if (failed) return "You can choose an online assistant for this question. Nothing is sent until you press Send."
        if (CurrentInformationIntent.needsSources(visibleQuestion)) {
            return if (localOnly) "This question may need current sources. Choose an online assistant to prepare it; nothing is sent until you press Send."
            else "This question may need current sources. Choose an online assistant and press Send; live search depends on that provider."
        }
        if (provider != ChatProvider.LOCAL || !fusion) return null
        val scope = FusionScopeAdvice.reason(visibleQuestion) ?: return null
        return "Fusion: $scope may be better suited to a configured online assistant, depending on its tools and context limit. Choose one and press Send; nothing is sent automatically."
    }
}

/** Advisory task-fit signals only. Never selects a provider, loads files or grants a send. */
internal object FusionScopeAdvice {
    private val definitionOrTransform = Regex(
        "^(?:please\\s+)?(?:translate|transcribe|copy|define|what (?:is|are|does)|how (?:does|do))\\b",
        RegexOption.IGNORE_CASE)
    private val researchTask = Regex("\\b(?:research|investigate|review|analy[sz]e|synthesi[sz]e|write|prepare|produce|conduct|perform|create)\\b", RegexOption.IGNORE_CASE)
    private val researchDepth = Regex("\\b(?:in[ -]depth|comprehensive|systematic|peer[ -]reviewed|academic|literature review|meta[ -]analysis|multiple sources|several sources|with (?:sources|citations)|evidence[ -]based)\\b", RegexOption.IGNORE_CASE)
    private val researchSubject = Regex("\\b(?:research|evidence|studies|literature|sources|citations|papers|review|report)\\b", RegexOption.IGNORE_CASE)
    private val synthesisTask = Regex("\\b(?:compare|reconcile|synthesi[sz]e|cross[ -]reference|analy[sz]e|combine)\\b", RegexOption.IGNORE_CASE)
    private val severalDocuments = Regex("\\b(?:multiple|several|many|all|two|three|four|five|[2-9]|[1-9][0-9]+)\\s+(?:(?:attached|long|lengthy|different)\\s+){0,2}(?:documents|reports|papers|files|books|articles)\\b", RegexOption.IGNORE_CASE)
    private val extendedTask = Regex("\\b(?:design|develop|plan|solve|prove|audit|build|create|write)\\b", RegexOption.IGNORE_CASE)
    private val extendedScope = Regex("\\b(?:end[ -]to[ -]end (?:architecture|plan|system)|production[ -]ready (?:architecture|system)|formal proof|multi[ -]step (?:proof|reasoning|analysis)|entire (?:book|codebase)|whole (?:repository|codebase))\\b", RegexOption.IGNORE_CASE)

    fun reason(question: String): String? {
        val text = question.take(16_000).trim()
        if (text.isEmpty() || definitionOrTransform.containsMatchIn(text)) return null
        return when {
            synthesisTask.containsMatchIn(text) && severalDocuments.containsMatchIn(text) -> "synthesis across several documents"
            researchTask.containsMatchIn(text) && researchDepth.containsMatchIn(text) && researchSubject.containsMatchIn(text) -> "in-depth research across sources"
            extendedTask.containsMatchIn(text) && extendedScope.containsMatchIn(text) -> "extended reasoning or planning"
            else -> null
        }
    }
}
