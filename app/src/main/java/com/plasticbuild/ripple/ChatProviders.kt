package com.plasticbuild.ripple

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.time.Clock

class ChatProvider private constructor(val key: String) {
    val title: String get() = when (key) { "lumo" -> "Lumo"; "local" -> "Local AI"; else -> ProviderRegistry.title(key) }
    val isLocal: Boolean get() = ProviderRegistry.isLocal(key)
    override fun equals(other: Any?) = other is ChatProvider && key == other.key
    override fun hashCode() = key.hashCode()
    override fun toString() = key
    companion object {
        @JvmField val LUMO = ChatProvider("lumo")
        @JvmField val LOCAL = ChatProvider("local")
        val BRAVE = ChatProvider("ask_brave")
        val GOOGLE = ChatProvider("google_ai")
        val DUCK = ChatProvider("duck_ai")
        val entries: List<ChatProvider> get() = ProviderRegistry.records.value.map { it.provider }
        @JvmStatic fun fromKey(value: String?): ChatProvider {
            if (value.isNullOrBlank()) return LUMO
            require(ProviderRegistry.validId(value)) { "Invalid provider identifier" }
            return when (value) { "lumo" -> LUMO; "local" -> LOCAL; "google_ai" -> GOOGLE; "duck_ai" -> DUCK; else -> ChatProvider(value) }
        }
    }
}

internal fun interface ChatCompletionBackend {
    suspend fun complete(
        context: Context, history: List<LumoMessage>, systemPrompt: String,
        visualSearchPrompt: Boolean, update: (String) -> Unit,
    ): String
}

/** Injectable adapters opt in only when they can record an actual terminal field. */
internal interface TerminalChatCompletionBackend : ChatCompletionBackend

/** Choosing Local is a routing boundary. A local failure is never retried online. */
internal class ChatProviderRouter(
    private val online: ChatCompletionBackend,
    private val local: ChatCompletionBackend,
) {
    suspend fun complete(
        provider: ChatProvider, context: Context, history: List<LumoMessage>,
        systemPrompt: String, visualSearchPrompt: Boolean, update: (String) -> Unit,
    ): String = when (provider) {
        ChatProvider.LUMO -> online
        ChatProvider.LOCAL -> local
        else -> throw IOException("This provider is unavailable. Choose another provider explicitly to continue.")
    }.complete(context, history, systemPrompt, visualSearchPrompt, update)
}

internal object ChatProviders {
    private suspend fun observeProvider(provider: ChatProvider, modelKey: String = "", visible: Boolean = true,
        request: suspend () -> String): String {
        if (!visible) return request()
        val ticket = ProviderHealth.begin(provider.key, modelKey)
        return try { request().also { ProviderHealth.succeed(provider.key, ticket) } }
        catch (failure: Throwable) { ProviderHealth.fail(provider.key, ticket, failure); throw failure }
    }
    private suspend fun localComplete(context: Context, history: List<LumoMessage>, system: String,
        visual: Boolean, reminder: String = "", selectedRoute: ResolvedLocalModel? = null,
        localModelUsed: suspend (LocalModelExecution) -> Unit = {}, onDelta: (String) -> Unit = {},
        executionPhase: LocalModelExecutionPhase = LocalModelExecutionPhase.ANSWER,
        preferSmallForText: Boolean = false, textNeed: LocalTextRequestNeed = LocalTextRequestNeed.EVERYDAY,
        maxOutputTokens: Int = LocalVisionRuntime.DEFAULT_OUTPUT_TOKENS, rambler: RamblerTurn? = null): String {
            val task = if (history.any { it.attachments.any { attachment -> attachment.images.isNotEmpty() } }) LocalModelTask.VISION else LocalModelTask.CHAT
            var rejection: LocalModelAdmissionRejection? = null
            val continuation = currentCoroutineContext()[AssistantContinuationRoute]
            var visibleAnswer = false
            suspend fun execute(route: ResolvedLocalModel): String {
                continuation?.route = route
                val files = route.files
                LocalVisionRuntime.initialize(context)
                val prompt = if (visual) LumoPromptSettings.forRequest(system) else system
                val answerHistory = if (continuation?.preparedHistory != null) history else rambler?.prepare(context, route, history, prompt) ?: history
                if (continuation != null && continuation.preparedHistory == null) continuation.preparedHistory = answerHistory
                val messages = LocalChatInput.messages(answerHistory, prompt, reminder)
                currentCoroutineContext().ensureActive()
                LocalModelManager.recordUse(route)
                localModelUsed(LocalModelExecution.builtin(route, executionPhase))
                currentCoroutineContext().ensureActive()
                // Only the outer visible-answer boundary may admit these genuine
                // answer deltas. Routing and helper requests leave the sink empty.
                return LocalComputeTimingScope.localExecution(executionPhase) {
                    LocalVisionRuntime.generate(files.modelPath, files.projectorPath, prompt, messages,
                        maxOutputTokens = maxOutputTokens, modelTask = route.task, onDelta = { value ->
                            if (value.isNotBlank()) visibleAnswer = true
                            onDelta(value)
                        })
                }
            }
            val route = continuation?.route ?: selectedRoute ?: LocalModelManager.resolveForTask(context, task, preferSmallForText, textNeed,
                onRejected = { rejection = it },
                releaseIdleOnInsufficientMemory = executionPhase == LocalModelExecutionPhase.ANSWER &&
                    (task == LocalModelTask.CHAT || task == LocalModelTask.VISION &&
                        currentCoroutineContext()[LocalComputeTimingScope]?.eligible == true))
                ?: throw IOException((rejection?.message() ?: "No suitable installed Local AI model is available. Check model settings and try again.") +
                    " Nothing was sent online.")
            return try {
                execute(route)
            } catch (failure: Exception) {
                val eligible = LocalFusion.enabled(context) && LocalFusion.bonsaiCoordinatorEnabled(context) &&
                    task == LocalModelTask.CHAT && textNeed != LocalTextRequestNeed.COMPLEX &&
                    route.profile.id == "bonsai2_4b_q2"
                if (failure is CancellationException || visibleAnswer || !eligible ||
                    history.lastOrNull()?.displayText == AssistantContinuation.CONTINUE) throw failure
                // One bounded local retry, never an online fallback and never after visible text.
                val fallback = LocalModelManager.resolveForTask(context, task, preferSmallForText = false,
                    textNeed = LocalTextRequestNeed.COMPLEX, onRejected = { rejection = it },
                    excludedProfileIds = setOf(route.profile.id),
                    requiredBackend = currentCoroutineContext()[LocalBenchmarkBackend]?.backend
                        ?: LocalInferencePreferences.backend(context)) ?: throw failure
                // The failed model owns none of the next model's worker/backend identity.
                // Prepared history stays intact; no partial text is replayed or sent online.
                continuation?.resetFailedPrimaryForFallback()
                execute(fallback)
            }
    }

    private data class AutomaticAnswerPlan(val fastAnswer: ResolvedLocalModel?, val capabilities: AutomaticCapabilitySelection,
        val decision: AutomaticTaskDecision? = null, val admittedTasker: ResolvedLocalModel? = null)

    /** A classifier can select app-owned context and a local tier, never rewrite or execute the request. */
    private suspend fun automaticAnswerPlan(context: Context, history: List<LumoMessage>,
        scope: AutomaticTaskScope, status: (String?) -> Unit,
        localModelUsed: suspend (LocalModelExecution) -> Unit,
        authorizeTasking: (suspend (ProviderRecord, String) -> Boolean)?,
        localModelFinished: suspend (LocalModelExecution) -> Unit): AutomaticAnswerPlan {
        val question = history.last().displayText ?: return AutomaticAnswerPlan(null, AutomaticCapabilitySelection.NONE)
        val deterministic = LocalTaskRouter.deterministic(question, hasHistory = history.size > 1)
        val fusion = LocalFusion.enabled(context)
        // Bonsai's prepass delegates complex work; primary/fallback admission remains resource-aware.
        val fast = if (fusion) null else LocalModelManager.resolveAutomaticFastTasker(context)
        var admittedTasker: ResolvedLocalModel? = null
        val decision = deterministic ?: if (!fusion &&
            AutomaticTaskingAiPreferences.selection(context) is AutomaticTaskingAi.Online) {
            status("Reviewing the selected tasking assistant...")
            try { AutomaticOnlineTasking.request(context, question, authorizeTasking)?.let(LocalTaskRouter::decode) }
            finally { status(null) }
        } else (LocalModelManager.resolvePreferredRouter(context) ?: fast)?.let { tasker ->
            status("Choosing an on-device model…")
            try {
                LocalTaskRouter.route(question) { system, user, maxTokens ->
                    val input = LocalChatInput.messages(listOf(LumoMessage("user", user)), system)
                    currentCoroutineContext().ensureActive()
                    LocalModelManager.recordUse(tasker)
                    val execution = LocalModelExecution.builtin(tasker, LocalModelExecutionPhase.ROUTING)
                    LocalRoutingLifetime.run(execution, localModelUsed, localModelFinished) {
                        currentCoroutineContext().ensureActive()
                        val backend = if (tasker.profile.id == "bonsai2_4b_q2" &&
                            DirectHexagonAvailability.available() && DirectNpuPresentation.catalogCompatible(tasker.profile))
                            RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON else RustInferenceWorkerBackend.CPU
                        LocalVisionRuntime.generateTaskRoute(tasker.files.modelPath, tasker.files.projectorPath, system, input,
                            maxOutputTokens = maxTokens, backend = backend).also { admittedTasker = tasker }
                    }
                }
            } finally { status(null) }
        }
        currentCoroutineContext().ensureActive()
        // The same immutable admitted route owns classification and any Fast answer.
        // File checks and device-resource admission remain in LocalModelManager.
        val plan = AutomaticTaskPlans.evaluate(scope, decision, fastInstalled = fast != null, fastAdmitted = fast != null)
        return AutomaticAnswerPlan(fast?.takeIf { plan.useInstalledFast }, plan.capabilities, decision, admittedTasker)
    }

    /** A detector check stays local and cannot delegate to an enabled online helper. */
    internal suspend fun reviewObjects(context: Context, workspaceId: WorkspaceId,
        history: List<LumoMessage>, prompt: String, status: (String?) -> Unit): String {
        val provider = ProviderRegistry.resolve(context, ChatProvider.LOCAL.key)
            ?: throw IOException("Local AI is unavailable.")
        if (!provider.enabled) throw IOException("Local AI is disabled.")
        ChatRoutingSettings.requireAllowed(context, provider)
        return LocalVisionRuntime.userRequest(context) {
            completeRequest(ChatProvider.LOCAL, context, history, prompt,
                visualSearchPrompt = false, personalize = false, update = {}, status = status,
                allowObjectObservations = false, workspaceId = workspaceId)
        }
    }

    /** Unseen preloads are strictly one local visual answer, with no tools or cloud path. */
    internal suspend fun preloadLocal(context: Context, history: List<LumoMessage>, systemPrompt: String,
        update: (String) -> Unit, replySource: (ReplySource) -> Unit = {}): String = LocalVisionRuntime.helperRequest(context) {
        val record = ProviderRegistry.resolve(context, ChatProvider.LOCAL.key)
            ?: throw IOException("Local AI is unavailable.")
        if (!record.enabled || record.kind != ProviderKind.LOCAL) throw IOException("Local AI is disabled.")
        ChatRoutingSettings.requireAllowed(context, record)
        completeRequest(ChatProvider.LOCAL, context, history, systemPrompt, visualSearchPrompt = true,
            personalize = false, update = update, allowObjectObservations = false, replySource = replySource)
    }

    /** App-owned Maps classification has one protocol, never a competing AI helper decision. */
    internal suspend fun mapDecision(provider: ChatProvider, context: Context, history: List<LumoMessage>,
        status: (String?) -> Unit): String {
        val record = ProviderRegistry.resolve(context, provider.key)
            ?: throw IOException("This local assistant is unavailable.")
        require(record.enabled && record.kind == ProviderKind.LOCAL)
        ChatRoutingSettings.requireAllowed(context, record)
        val latest = history.lastOrNull()?.takeIf { it.role == "user" && it.attachments.isEmpty() }
            ?: throw IOException("Name a place in your question.")
        val visible = latest.displayText?.takeIf { it.isNotBlank() }
            ?: throw IOException("Name a place in your question.")
        // This is a private classifier, not ordinary chat. Main-chat prose,
        // reply formats and helper protocols can make a small model answer
        // the question instead of returning the one structured tool request.
        val classifier = "Classify this user's latest request for an Android phone app's Maps tool, using earlier conversation only to resolve explicit corrections and references. " +
            "For a physical place request return ONLY {\"ripple_map_search\":{\"query\":\"place words copied exactly from the user\"}}. " +
            "Keep nearby, near me and named cities. Example: I could use a coffee nearby -> " +
            "{\"ripple_map_search\":{\"query\":\"coffee nearby\"}}. " +
            "For a non-place question return ONLY NONE. Do not answer the user, explain, invent places or add words."
        return LocalVisionRuntime.userRequest(context) {
            completeRequest(provider, context, modelInputHistory(history.takeLast(8)), classifier,
                visualSearchPrompt = false, personalize = false, status = status, internalDecision = true, update = {})
        }
    }

    internal fun withFinalAnswerStyle(prompt: String, style: String, phase: AssistantHelpPhase): String =
        if (style.isBlank() || phase != AssistantHelpPhase.ANSWER && phase != AssistantHelpPhase.FINAL) prompt
        else prompt + "\n\n" + style

    suspend fun complete(
        provider: ChatProvider, context: Context, history: List<LumoMessage>,
        systemPrompt: String, visualSearchPrompt: Boolean, personalize: Boolean = false,
        status: (String?) -> Unit = {}, explicitSend: ChatRoutingSettings.ExplicitSend? = null,
        authorizeOnlineHelper: (suspend (ChatProvider) -> Boolean)? = null,
        authorizeTasking: (suspend (ProviderRecord, String) -> Boolean)? = null,
        authorizeLocation: (suspend (String) -> Boolean)? = null,
        onlineMediaMode: OnlineMediaMode? = null,
        authorizeOnlineMedia: (suspend () -> OnlineMediaMode?)? = null,
        toolUsed: suspend (String) -> Unit = {}, toolEvent: suspend (ToolEvent) -> Unit = {},
        workspaceId: WorkspaceId = WorkspaceStore.id(context), deviceClock: Clock? = null, regeneration: Boolean = false,
        allowObjectObservations: Boolean = true, deferredLocalToolContext: Boolean = false,
        singleProviderPreparation: Boolean = false,
        localModelUsed: suspend (LocalModelExecution) -> Unit = {},
        localModelFinished: suspend (LocalModelExecution) -> Unit = {},
        finalAnswerStyle: String = "", ramblerExplicitHandoff: Boolean = false, replySource: (ReplySource) -> Unit = {}, update: (String) -> Unit,
    ): String {
        // One immutable choice owns this reply, including a later FINAL phase.
        // Toggling Thinking while busy changes only the next admitted request.
        val replyPolicy = LocalReplyLimitPreferences.capture(context)
        var continuingVisibleReply = false
        val replySources = ReplySourceSelection(replySource)
        val referenceHistory = SelectedTextSearch.modelHistory(history)
        val rambler = if (provider == ChatProvider.LOCAL) RamblerTurn(RamblerPreferences.capture(context),
            referenceHistory, ramblerExplicitHandoff, localModelUsed, localModelFinished,
            expectedLongReply = replyPolicy?.thinking == true) else null
        try {
        // Resolve from disk before deciding the local/privacy boundary. A restored
        // imported connection must not depend on a previously populated UI cache.
        val record = ProviderRegistry.resolve(context, provider.key)
            ?: throw IOException("This provider connection was removed. Your chat is kept; choose a provider to continue.")
        if (!record.enabled) throw IOException("This provider is disabled.")
        ChatRoutingSettings.requireAllowed(context, record, explicitSend)
        currentCoroutineContext().ensureActive()
        // The website is an explicit destination, not a generic API or hidden helper.
        // Do not forward the app system prompt, summaries or original attachments.
        // The visible broker separately captures bounded saved notes only when
        // this workspace's explicit Share memory with Brave preference is on.
        if (provider == ChatProvider.BRAVE) {
            replySource(ReplySource.BRAVE)
            return observeProvider(provider, visible = !singleProviderPreparation) { BraveWebsiteNative.complete(context, referenceHistory,
                BraveWebsitePurpose.ANSWER, status, explicitSend, update, onlineMediaMode, authorizeOnlineMedia,
                finalAnswerStyle = finalAnswerStyle) }
        }
        if (provider == ChatProvider.GOOGLE) {
            replySource(ReplySource.provider(provider))
            return observeProvider(provider, visible = !singleProviderPreparation) { GoogleWebsiteNative.complete(context, referenceHistory,
                status, explicitSend, update, onlineMediaMode, authorizeOnlineMedia, finalAnswerStyle = finalAnswerStyle) }
        }
        if (provider == ChatProvider.DUCK) {
            replySource(ReplySource.provider(provider))
            return observeProvider(provider, DuckAiSettings.model(context), !singleProviderPreparation) { DuckAiWebsiteNative.complete(context, history,
                status, explicitSend, update, onlineMediaMode, authorizeOnlineMedia, finalAnswerStyle = finalAnswerStyle) }
        }
        // Preparing another screen-search tab is one answer from that destination.
        // It has no foreground Local AI ticket and must not start a helper/decision
        // or wait for the model loading in a different tab.
        if (singleProviderPreparation) {
            require(!provider.isLocal)
            val preparationMediaMode = onlineMediaMode ?: OnlineMediaSettings.mode(context)
            if (PrivacyProcessingSettings.enabled(context) || preparationMediaMode != OnlineMediaMode.ERASE_METADATA)
                throw IOException("Open this tab to resolve its local photo preparation first.")
            return PrivacyProcessing.guard(context) {
                completeRequest(provider, context, referenceHistory,
                    withFinalAnswerStyle(systemPrompt, finalAnswerStyle, AssistantHelpPhase.ANSWER),
                    visualSearchPrompt, personalize = false, update = update, status = status,
                    explicitSend = explicitSend, allowObjectObservations = false,
                    mediaRequest = OnlineMediaRequest(context, preparationMediaMode), workspaceId = workspaceId,
                    replySource = replySource)
            }
        }
        if (BraveWebsiteSettings.useForTranslation(context) &&
            referenceHistory.lastOrNull()?.takeIf { it.role == "user" && it.attachments.isEmpty() }?.let {
                AssistantTranslationRequest.decide(it.displayText.orEmpty()) is AssistantTranslationRequest.Decision.Translate
            } == true) {
            replySource(ReplySource.BRAVE)
            return observeProvider(ChatProvider.BRAVE) { BraveWebsiteNative.complete(context, referenceHistory,
                BraveWebsitePurpose.TRANSLATION, status, null, update) }
        }
        LocalDeviceTime.primaryReply(record, referenceHistory, visualSearchPrompt,
            deviceClock ?: Clock.systemDefaultZone())?.let { reply ->
            ToolLifecycle.run(LocalDeviceTime.TOOL, toolEvent) {
                currentCoroutineContext().ensureActive()
                toolUsed(LocalDeviceTime.TOOL)
            }
            currentCoroutineContext().ensureActive()
            replySource(ReplySource.RIPPLE)
            update(reply)
            return reply
        }
        LocalAssistantCapabilities.capabilityReply(context, record, referenceHistory, visualSearchPrompt)?.let { reply ->
            currentCoroutineContext().ensureActive()
            replySource(ReplySource.RIPPLE)
            update(reply)
            return reply
        }
        // Shared by every installed local profile, Fusion, imported local chat and
        // phone-assistant chat. Passive preloads and private helpers bypass this entry.
        val modelHistory = modelInputHistory(referenceHistory)
        val ghost = GhostOnlinePolicy.active()
        if (ghost) OnlineLookupIntent.preferredSource(referenceHistory)?.takeUnless { GhostOnlinePolicy.allowsSource(it) }?.let { source ->
            throw IOException("${source.title} is unavailable in Ghost chats. Choose Brave or DuckDuckGo.")
        }
        val question = referenceHistory.lastOrNull { it.role == "user" }?.displayText.orEmpty()
        // Small local models do worse when an ordinary question is surrounded
        // by two full inventories and handoff protocols. Relevant primary native
        // turns receive a compact tool reminder; ordinary turns do not. The
        // longer current-information contract is only relevant to live facts.
        val primaryInstructions = if (provider.isLocal && CurrentInformationIntent.needsSources(question))
            LocalAssistantCapabilities.append(context, provider, systemPrompt, question) else systemPrompt
        val instructions = primaryInstructions + if (ghost) GhostOnlinePolicy.INSTRUCTION else ""
        val localAccess = if (record.kind == ProviderKind.LOCAL) LocalAssistantCapabilities.access(context, provider) else null
        val mediaRequest = OnlineMediaRequest(context, onlineMediaMode, authorizeOnlineMedia)
        // Resolve an online primary's actual photo choice before deciding whether
        // its saved description default implicitly enables local assistance.
        val primaryMediaMode = if (ghost && record.kind == ProviderKind.LOCAL) OnlineMediaMode.LOCAL_DESCRIPTION
            else if (record.kind != ProviderKind.LOCAL && OnlineMediaProcessing.hasPhotos(modelHistory))
            PrivacyProcessing.guard(context) { mediaRequest.resolve(modelHistory) } else onlineMediaMode
        val helpPolicy = OnlineMediaProcessing.helpPolicy(context, record.kind == ProviderKind.LOCAL, primaryMediaMode, modelHistory)
        var visibleLocalReply = false
        var onlineToolContext: OnlineToolInput? = null
        var onlineHelperAttempted = false
        val experimentRecovery = LocalExperimentRecovery()
        var primaryBudget: LocalInferenceBudget? = null
        // Normal delegation and typed recovery share the same consent/media/transport gates.
        val backend = AssistantHelpBackend { invocation, progress ->
            val recovery = currentCoroutineContext()[AssistantRecoveryTransportCheck]
            recovery?.check()
            val destination = ProviderRegistry.resolve(context, invocation.provider.key)
                ?: throw IOException("The helper or primary connection was removed. Choose another connection in Settings.")
            if (!destination.enabled) throw IOException("This assistant connection is disabled.")
            recovery?.check()
            if (record.kind == ProviderKind.LOCAL && destination.kind == ProviderKind.LOCAL &&
                invocation.phase != AssistantHelpPhase.HELPER) visibleLocalReply = true
            val approval = explicitSend?.forPhase(invocation.phase)
            ChatRoutingSettings.requireAllowed(context, destination, approval)
            if (invocation.phase == AssistantHelpPhase.HELPER &&
                (destination.kind == ProviderKind.LOCAL) == (record.kind == ProviderKind.LOCAL))
                throw IOException("The selected helper is not an available assistant of the requested type.")
            if (invocation.phase == AssistantHelpPhase.HELPER && destination.kind != ProviderKind.LOCAL) {
                // The model-picker, voice submission and primary Send
                // do not grant consent for a different online helper.
                // Headless callers fail closed without a UI approval.
                OnlineHelpConsent.requireApproval(context, invocation.provider, authorizeOnlineHelper)
                recovery?.check()
                ChatRoutingSettings.requireAllowed(context, destination)
                if (recovery == null) onlineHelperAttempted = true
            }
            val captureSource = { value: ReplySource -> replySources.capture(invocation.phase, value) }
            val captureLocal: suspend (LocalModelExecution) -> Unit = { execution ->
                if (execution.phase == LocalModelExecutionPhase.ANSWER)
                    captureSource(ReplySource.local(invocation.provider, destination.title, execution))
                localModelUsed(execution)
            }
            val dispatch: suspend () -> String = dispatch@ {
                // The explicit heterogeneous mode owns only a fresh plain Local text turn.
                // Unsupported input/capability returns before either experimental endpoint starts.
                experimentalAutomatic(context, provider, invocation, referenceHistory, replyPolicy,
                    deferredLocalToolContext, ghost, workspaceId, deviceClock, finalAnswerStyle, progress, status,
                    captureLocal, localModelFinished, experimentRecovery)?.let { return@dispatch it }
                // Ask before provider or online-tool work. A text-only
                // phase does not authorize photos added by a later phase.
                if (destination.kind != ProviderKind.LOCAL) mediaRequest.resolve(invocation.history)
                recovery?.check()
                // Recovery is one read-only helper, with no auxiliary search/location work.
                val prepared = if (recovery != null) OnlineToolInput(invocation.history, invocation.systemPrompt, "")
                else if (invocation.phase == AssistantHelpPhase.FINAL && !invocation.provider.isLocal && onlineToolContext != null)
                    onlineToolContext!!.forFinal(invocation)
                else AssistantOnlineTools.prepare(context, modelHistory, invocation, authorizeLocation, status, toolUsed, toolEvent = toolEvent).also {
                    if (!invocation.provider.isLocal) onlineToolContext = it
                }
                recovery?.check()
                ChatRoutingSettings.requireAllowed(context, destination, approval)
                // Keep non-local/non-deferred operations outside tasking fact collection.
                val scope = if (deferredLocalToolContext && invocation.provider == ChatProvider.LOCAL) {
                    val fusion = LocalFusion.enabled(context)
                    AutomaticTaskScope.fromHistory(
                    mode = when {
                        fusion -> AutomaticModelMode.FUSION
                        LocalModelManager.automatic(context) -> AutomaticModelMode.AUTOMATIC
                        else -> AutomaticModelMode.MANUAL
                    },
                    role = when (invocation.phase) {
                        AssistantHelpPhase.ANSWER -> AutomaticRequestRole.PRIMARY_ANSWER
                        AssistantHelpPhase.FINAL -> AutomaticRequestRole.FINAL_ANSWER
                        AssistantHelpPhase.HELPER -> AutomaticRequestRole.HELPER
                        AssistantHelpPhase.DECISION -> AutomaticRequestRole.INTERNAL_DECISION
                    },
                    enabled = if (fusion) LocalFusion.bonsaiCoordinatorEnabled(context)
                        else LocalAutomaticTaskingPreferences.enabled(context),
                    deferredMainChat = deferredLocalToolContext,
                    visual = invocation.visualSearch, history = prepared.history).let {
                        AutomaticHelpDecisionPolicy.forRouting(it, provider, invocation.provider, invocation.phase)
                    } } else null
                val automatic = if (scope != null && AutomaticTaskPlans.evaluate(scope).eligible)
                    automaticAnswerPlan(context, prepared.history, scope, status, localModelUsed, authorizeTasking, localModelFinished) else null
                rambler?.admittedTasker = automatic?.admittedTasker
                if (automatic?.capabilities?.let { it != AutomaticCapabilitySelection.NONE } == true) rambler?.hasToolContext = true
                // The invariant core remains in the original prompt. Only append the
                // selected app-owned modules; user/history/custom instructions stay intact.
                val modules = if (deferredLocalToolContext && invocation.provider == ChatProvider.LOCAL)
                    AssistantToolInventory.forAutomaticTask(context,
                        automatic?.capabilities ?: AutomaticCapabilitySelection.NONE) else ""
                val answerPrompt = withFinalAnswerStyle(if (modules.isEmpty()) prepared.prompt else prepared.prompt + "\n\n" + modules,
                    finalAnswerStyle, invocation.phase)
                val modelExecution: suspend (LocalModelExecution) -> Unit = if (invocation.provider == provider &&
                    invocation.phase != AssistantHelpPhase.HELPER)
                    localModelUsed else { _: LocalModelExecution -> }
                val preferSmallForText = LocalFusionPolicy.prefersSmallText(replyPolicy, provider, invocation.provider, invocation.phase)
                val textNeed = when {
                    !preferSmallForText || invocation.visualSearch -> LocalTextRequestNeed.EVERYDAY
                    LocalFusion.enabled(context) &&
                        LocalFusionPolicy.isTrivialFirstTurn(referenceHistory) -> LocalTextRequestNeed.TRIVIAL
                    else -> LocalFusionPolicy.textRequestNeed(referenceHistory, automatic?.decision)
                }
                completeRequest(invocation.provider, context, prepared.history, answerPrompt,
                    invocation.visualSearch, invocation.personalize, progress,
                    internalDecision = invocation.phase == AssistantHelpPhase.DECISION,
                    finalAnswer = invocation.phase == AssistantHelpPhase.FINAL,
                    allowWebSearch = prepared.allowWebSearch,
                    reinforceTools = invocation.phase == AssistantHelpPhase.ANSWER || invocation.phase == AssistantHelpPhase.DECISION,
                    status = { value -> status(if (value == null || prepared.summary.isEmpty()) value else "$value ${prepared.summary}") }, explicitSend = approval,
                    objectToolUsed = toolUsed, objectToolEvent = toolEvent, allowObjectObservations = allowObjectObservations, mediaRequest = mediaRequest, workspaceId = workspaceId, deviceClock = deviceClock,
                    selectedLocalRoute = LocalFusionPolicy.taskerAnswerRoute(automatic?.fastAnswer, preferSmallForText, textNeed), localModelUsed = modelExecution,
                    streamAnswer = invocation.phase == AssistantHelpPhase.ANSWER || invocation.phase == AssistantHelpPhase.FINAL,
                    preferSmallForText = preferSmallForText, textNeed = textNeed,
                    replyPolicy = replyPolicy.takeIf { destination.kind == ProviderKind.LOCAL &&
                        (invocation.phase == AssistantHelpPhase.ANSWER || invocation.phase == AssistantHelpPhase.FINAL) },
                    websitePurpose = AutomaticHelpDecisionPolicy.websitePurpose(invocation.phase),
                    finalAnswerStyle = finalAnswerStyle.takeIf {
                        invocation.phase == AssistantHelpPhase.ANSWER || invocation.phase == AssistantHelpPhase.FINAL
                    }.orEmpty(), replySource = captureSource,
                    rambler = rambler.takeIf { invocation.provider == ChatProvider.LOCAL &&
                        invocation.phase in setOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.FINAL) },
                    continuationStarted = { continuingVisibleReply = true })
            }
            val answer = if (destination.kind == ProviderKind.LOCAL) {
                // The whole operation already owns its local lifetime.
                // Helpers cannot restart the engine after Stop or Home.
                AssistantPrimaryRecovery.localPhase(provider, invocation.provider, invocation.phase, primaryBudget) {
                    LocalVisionRuntime.assistantPhaseRequest(context, provider, invocation.provider, invocation.phase, dispatch)
                }
            } else if (invocation.phase == AssistantHelpPhase.HELPER) ToolLifecycle.run(destination.title, toolEvent) { PrivacyProcessing.guard(context, dispatch) }
            else PrivacyProcessing.guard(context, dispatch)
            recovery?.check()
            if (invocation.phase == AssistantHelpPhase.HELPER) toolUsed(
                if (recovery == null) destination.title else "${destination.title} · online recovery")
            recovery?.check()
            answer

        }
        val operation: suspend () -> String = {
            AssistantHelpSettings.guard(context) {
                AssistantDelegation.complete(provider, modelHistory, instructions, visualSearchPrompt, personalize,
                    helpPolicy.allowLocalHelper, ChatRoutingSettings.automaticOnlineHelp(context, provider),
                    AssistantHelpSettings.onlineProvider(context), backend, onlinePermitted = !ChatRoutingSettings.localOnly(context) && (localAccess == null || localAccess.onlineHelper != null),
                    currentInformationHandoff = localAccess?.let(LocalAssistantCapabilities::currentInformationHandoff)
                        ?: "Choose a search engine or online assistant and press Send to check current information.",
                    directHelperAnswer = { visibleLocalReply = false; replySources.adoptDirectHelper() },
                    allowUncertainLookup = LocalFusion.enabled(context),
                    update = { value -> update(if (visibleLocalReply && !continuingVisibleReply) replyPolicy.apply(value) else value) })
            }
        }
        val completeWithRecovery: suspend () -> String = {
        AssistantPrimaryRecovery.complete(
            provider, currentCoroutineContext()[AssistantRecoveryOwner],
            recoveryAllowed = ChatRoutingSettings.automaticOnlineHelp(context, provider) &&
                !ChatRoutingSettings.localOnly(context) && (localAccess == null || localAccess.onlineHelper != null),
            history = modelHistory, stopped = { LocalVisionRuntime.paused.value },
            helperAlreadyUsed = { onlineHelperAttempted || experimentRecovery.blocksRecovery() }, boundedLocalReply = !replyPolicy.thinking,
            recoveryReachable = { helper ->
                val helperKind = ProviderRegistry.records.value.firstOrNull { it.id == helper.key }?.kind
                AssistantPrimaryRecovery.canReachRecovery(DeviceConnectivity.read(context), helperKind)
            },
            backend = AssistantHelpRecoveryBackend { invocation, recheck ->
                kotlinx.coroutines.withContext(AssistantRecoveryTransportCheck(recheck)) {
                    recheck()
                    backend.complete(invocation) { }.also { recheck() }
                }
            }, update = { recoveredAnswer ->
                // Replace an incomplete local stream; the helper owns this complete answer.
                visibleLocalReply = false
                replySources.adoptDirectHelper()
                update(recoveredAnswer)
            }, primary = { budget ->
                primaryBudget = budget
                if (record.kind != ProviderKind.LOCAL && helpPolicy.requiresLocalRuntime)
                    LocalVisionRuntime.helperRequest(context, operation)
                else operation()
            })
        }
        // Resume an explicit local request before taking its recovery snapshot.
        // Keep this ticket through the helper too, so Stop cancels both phases.
        // The ordinary Lumo path already owns a ticket; this inherits it.
        val result = try {
            if (record.kind == ProviderKind.LOCAL)
                LocalVisionRuntime.userRequest(context, completeWithRecovery)
            else completeWithRecovery()
        } catch (failure: Throwable) {
            // Build 60: completed sentences kept visible during an online recovery helper are
            // provisional. When no helper answer replaces them, a failed reply shows nothing.
            if (record.kind == ProviderKind.LOCAL) update("")
            throw failure
        }
        // A private help decision can itself be the final plain answer. Apply
        // the same snapshot there without truncating its internal protocol.
        val answer = if (visibleLocalReply && !continuingVisibleReply) replyPolicy.apply(result) else result
        val researched = onlineToolContext
        researched?.requireCurrentSources(context)
        currentCoroutineContext().ensureActive()
        if (researched != null && researched.sourceFingerprint != null) {
            val cited = OnlineCitations.bind(answer, researched.evidence)
            OnlineEvidenceCard.create(researched.evidence)?.let { attachment ->
                currentCoroutineContext()[OnlineEvidenceOutput]?.publish(OnlineEvidenceReply(cited, attachment))
            }
            if (cited != answer) update(cited)
            return cited
        }
        return answer
        } finally { status(null) }
    }

    /** Fresh reference facts accompany only the latest native turn, never saved history or online input. */
    internal fun localTurnReminder(context: Context, provider: ChatProvider, history: List<LumoMessage>,
        reinforceTools: Boolean, @Suppress("UNUSED_PARAMETER") internalDecision: Boolean = false, deviceClock: Clock? = null): String {
        if (!provider.isLocal || !reinforceTools) return ""
        val tools = if (reinforceTools) LocalAssistantCapabilities.turnReminder(context, provider,
            history.lastOrNull { it.role == "user" }?.displayText.orEmpty()) else ""
        val question = history.lastOrNull { it.role == "user" }?.displayText.orEmpty()
        return listOf(LocalDeviceTime.relevantContext(question, deviceClock ?: Clock.systemDefaultZone()), tools)
            .filter(String::isNotEmpty).joinToString("\n")
    }

    /** The same preparation used by real requests; ownership never consults later selection. */
    internal suspend fun personalizedInput(context: Context, workspaceId: WorkspaceId, provider: ChatProvider,
        history: List<LumoMessage>, systemPrompt: String, personalize: Boolean): SnapshotContextInput {
        val content = WorkspaceStore.bound(context, workspaceId)
        val memory = if (personalize) UserMemoryStore.prompt(content,
            history.lastOrNull { it.role == "user" }?.displayText.orEmpty(),
            if (provider.isLocal) 2200 else 8000, provider) else ""
        return LocalSnapshotContext.prepare(provider, personalize, content, modelInputHistory(history), systemPrompt + memory)
    }

    private suspend fun experimentalAutomatic(context: Context, primary: ChatProvider,
        invocation: AssistantHelpInvocation, referenceHistory: List<LumoMessage>, reply: LocalReplyPolicy,
        deferredMain: Boolean, ghost: Boolean, workspaceId: WorkspaceId, deviceClock: Clock?, finalStyle: String,
        update: (String) -> Unit, status: (String?) -> Unit,
        used: suspend (LocalModelExecution) -> Unit, finished: suspend (LocalModelExecution) -> Unit,
        experimentRecovery: LocalExperimentRecovery): String? {
        val prompt = withFinalAnswerStyle(invocation.systemPrompt + reply.instructions().let {
            if (it.isEmpty()) "" else "\n\n$it"
        }, finalStyle, invocation.phase)
        if (!LocalHeterogeneousPolicy.eligible(LocalHeterogeneousPreferences.enabled(context),
                LocalModelManager.automatic(context), LocalFusion.enabled(context),
                LocalAutomaticTaskingPreferences.enabled(context) && AutomaticTaskingAiPreferences.selection(context) == AutomaticTaskingAi.LocalFast,
                primary == ChatProvider.LOCAL && invocation.provider == ChatProvider.LOCAL,
                invocation.phase == AssistantHelpPhase.ANSWER, deferredMain, reply.thinking, ghost,
                false, invocation.visualSearch, referenceHistory, prompt) ||
            invocation.history != referenceHistory) return null
        val question = referenceHistory.single().text
        val acceptedTurn = currentCoroutineContext()[AssistantRecoveryOwner] ?: return null
        val accepted = acceptedTurn.current()
        if (!accepted.ownerCurrent) return null
        // Keep existing direct/feature/current-information paths; no redundant classifier load.
        if (LocalTaskRouter.deterministic(question) != null || CurrentInformationIntent.needsSources(question) ||
            !RustTaskRoutingPolicy.acceptable(question)) return null
        // Home permits personalization even when no memory/reference contributes input.
        // Run the existing preparation first; never bypass or drop added private context.
        val referenced = personalizedInput(context, workspaceId, ChatProvider.LOCAL, referenceHistory,
            prompt, invocation.personalize)
        if (!LocalHeterogeneousPolicy.unextendedInput(referenceHistory, prompt, referenced)) return null
        val reminder = localTurnReminder(context, ChatProvider.LOCAL, referenceHistory, true, deviceClock = deviceClock)
        val answerText = LocalChatInput.requireTextBudget(referenceHistory, prompt, reminder).single()
        if (prompt.toByteArray(Charsets.UTF_8).size + answerText.toByteArray(Charsets.UTF_8).size >
            LocalHeterogeneousPolicy.MAX_INPUT_BYTES) return null
        val models = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            LocalHeterogeneousExperiment.models(context)
        } ?: return null
        check(acceptedTurn.current() == accepted) { "The accepted experimental turn changed before startup." }
        // No CPU retry. Normal configured/consented typed recovery is eligible only after
        // both exact experimental processes are dead and the exclusive gate confirms retirement.
        return ChatProgress.local(false, status) {
            localAnswer(context, prompt, update, false, true, reply) { delta ->
                LocalVisionRuntime.experimentalText(context, models, prompt, question, answerText, accepted, experimentRecovery, used, finished, delta)
            }
        }
    }

    private suspend fun localAnswer(context: Context, prompt: String, update: (String) -> Unit,
        internalDecision: Boolean, visibleAnswer: Boolean, replyPolicy: LocalReplyPolicy?,
        generate: suspend ((String) -> Unit) -> String): String =
        if (visibleAnswer && !internalDecision && LocalAnswerStreaming.enabled(context))
            LocalAnswerStreaming.generate(prompt, update, replyPolicy, generate)
        else {
            // Check the complete native result before applying a display cap;
            // hidden instructions beyond that cap must still fail the guard.
            val result = AssistantOutputGuard.checked(generate {}, prompt, internalDecision)
            val visible = replyPolicy?.apply(result) ?: result
            if (!internalDecision) update(visible)
            visible
        }

    /** Called only after the primary provider/model and attachment processing have been captured. */
    internal suspend fun continueCaptured(history: List<LumoMessage>, enabled: Boolean, update: (String) -> Unit,
        canReplayAttachments: Boolean = false,
        generate: suspend (List<LumoMessage>, (String) -> Unit) -> String): String {
        if (!enabled) return generate(history, update)
        val visible = StringBuilder()
        return AssistantContinuation.run(canReplayMedia = canReplayAttachments || history.all { it.attachments.isEmpty() }, maxMillis = 180_000L,
            emit = { piece -> visible.append(piece); update(visible.toString()) }) { accepted, delta ->
            var delivered = ""
            val result = generate(AssistantContinuation.history(history, accepted)) { value ->
                check(value.startsWith(delivered)) { "The provider changed its continuation stream." }
                delta(value.substring(delivered.length)); delivered = value
            }
            check(result.startsWith(delivered)) { "The provider changed its continuation result." }
            delta(result.substring(delivered.length))
            result
        }
    }

    private suspend fun completeRequest(
        provider: ChatProvider, context: Context, history: List<LumoMessage>,
        systemPrompt: String, visualSearchPrompt: Boolean, personalize: Boolean, update: (String) -> Unit,
        internalDecision: Boolean = false, finalAnswer: Boolean = false, status: (String?) -> Unit = {},
        explicitSend: ChatRoutingSettings.ExplicitSend? = null,
        allowWebSearch: Boolean = true,
        reinforceTools: Boolean = false,
        objectToolUsed: suspend (String) -> Unit = {},
        objectToolEvent: suspend (ToolEvent) -> Unit = {},
        allowObjectObservations: Boolean = true,
        mediaRequest: OnlineMediaRequest? = null,
        workspaceId: WorkspaceId = WorkspaceStore.id(context),
        deviceClock: Clock? = null,
        selectedLocalRoute: ResolvedLocalModel? = null,
        localModelUsed: suspend (LocalModelExecution) -> Unit = {},
        streamAnswer: Boolean = false,
        preferSmallForText: Boolean = false,
        textNeed: LocalTextRequestNeed = LocalTextRequestNeed.EVERYDAY,
        replyPolicy: LocalReplyPolicy? = null,
        websitePurpose: BraveWebsitePurpose = BraveWebsitePurpose.ANSWER,
        finalAnswerStyle: String = "",
        replySource: (ReplySource) -> Unit = {},
        rambler: RamblerTurn? = null,
        continuationStarted: () -> Unit = {},
    ): String {
        checkAssistantRecoveryTransport()
        val record = if (provider != ChatProvider.LUMO && provider != ChatProvider.LOCAL) ProviderRegistry.resolve(context, provider.key)
            ?: throw IOException("This provider connection was removed. Your chat is kept; choose a provider to continue.") else null
        if (record?.kind == ProviderKind.BRAVE_WEBSITE) {
            if (internalDecision) throw IOException("Brave AI needs a visible request and fresh website review; it is not a hidden API classifier.")
            // Same request-owned photo choice as the primary; a helper never re-asks or widens it.
            replySource(ReplySource.BRAVE)
            return observeProvider(provider, visible = streamAnswer && !internalDecision) { BraveWebsiteNative.complete(context, history,
                websitePurpose, status, explicitSend, update, mediaRequest = mediaRequest, finalAnswerStyle = finalAnswerStyle) }
        }
        if (record?.kind == ProviderKind.GOOGLE_WEBSITE) {
            if (internalDecision) throw IOException("Google AI needs its visible website chat; it is not a hidden API classifier.")
            replySource(ReplySource.provider(provider))
            return observeProvider(provider, visible = streamAnswer && !internalDecision) { GoogleWebsiteNative.complete(context, history,
                status, explicitSend, update, finalAnswerStyle = finalAnswerStyle) }
        }
        if (record?.kind == ProviderKind.DUCK_WEBSITE) {
            if (internalDecision) throw IOException("Duck.ai needs its visible website chat; it is not a hidden API classifier.")
            replySource(ReplySource.provider(provider))
            return observeProvider(provider, DuckAiSettings.model(context), streamAnswer && !internalDecision) { DuckAiWebsiteNative.complete(context, history,
                status, explicitSend, update, finalAnswerStyle = finalAnswerStyle) }
        }
        val continuing = streamAnswer && !internalDecision
        if (continuing) continuationStarted()
        // The character preference bounds segment work, never hides part of the accepted answer.
        val answerInstructions = if (continuing && replyPolicy?.maxCharacters != null)
            "Aim for ${replyPolicy.maxCharacters} Unicode characters per reply segment when practical. Use concise, complete sentences. " +
                "Complete every part of the original request; do not omit requested items to fit a reply segment. " +
                "Keep required structured tool requests complete and unchanged."
            else replyPolicy?.instructions().orEmpty()
        val requestPrompt = if (answerInstructions.isEmpty()) systemPrompt else systemPrompt + "\n\n" + answerInstructions
        val referenced = personalizedInput(context, workspaceId, provider, history, requestPrompt, personalize)
        checkAssistantRecoveryTransport()
        val prepared = if (provider.isLocal) referenced else (mediaRequest ?: OnlineMediaRequest(context)).prepare(referenced.history, referenced.systemPrompt)
        checkAssistantRecoveryTransport()
        // Fresh app-owned capability context is native input only. Saved/displayed
        // user text remains exact; hidden helpers and preloads receive no tool hint.
        val reminder = localTurnReminder(context, provider, history, reinforceTools, internalDecision, deviceClock)
        val localPhotoCandidate = if (provider.isLocal && (!internalDecision || reinforceTools)) {
            LocalObjectObservations.prompt(context, prepared.history, prepared.systemPrompt,
                allowObjectObservations = allowObjectObservations) { image ->
                ToolLifecycle.run(ObjectDetectionRequest.TOOL, objectToolEvent) {
                    ObjectDetectionRequest.detectImage(context, image)
                }.also { objectToolUsed(ObjectDetectionRequest.TOOL) }
            }
        } else prepared.systemPrompt
        val localPhotoPrompt = if (provider.isLocal) LocalObjectObservations.fitBudget(
            prepared.systemPrompt, localPhotoCandidate,
            finalPromptTransform = { if (visualSearchPrompt) LumoPromptSettings.forRequest(it) else it },
            turnReminder = reminder, history = prepared.history) else prepared.systemPrompt
        val requestHistory = if (record?.vision == false && prepared.history.any { it.attachments.any { attachment -> attachment.images.isNotEmpty() } }) {
            status("Reading attachment text locally…")
            AttachmentTextFallback.prepare(context, prepared.history)
        } else prepared.history
        checkAssistantRecoveryTransport()
        val observationTicket = if (streamAnswer && !internalDecision) ProviderHealth.begin(provider.key,
            if (provider == ChatProvider.LUMO) LumoModelSettings.get(context).id else record?.effectiveModel.orEmpty()) else null
        var observationFailed = false
        try {
        if (provider == ChatProvider.LOCAL) {
            // Same system prompt localComplete sends natively; the turn reminder is native input too.
            val nativePrompt = if (visualSearchPrompt) LumoPromptSettings.forRequest(localPhotoPrompt) else localPhotoPrompt
            val outputTokens = LocalReplyTokenBudget.forRequest(replyPolicy, internalDecision, nativePrompt + "\n" + reminder)
            return ChatProgress.local(finalAnswer, status) { localAnswer(
            context, nativePrompt, update, internalDecision, streamAnswer, if (continuing) null else replyPolicy) { delta ->
                suspend fun segment(segmentHistory: List<LumoMessage>, sink: (String) -> Unit) =
                    localComplete(context, segmentHistory, localPhotoPrompt, visualSearchPrompt, reminder,
                    selectedLocalRoute, { execution ->
                        replySource(ReplySource.local(provider, "Local AI", execution))
                        localModelUsed(execution)
                    }, sink,
                    executionPhase = if (internalDecision) LocalModelExecutionPhase.DECISION else LocalModelExecutionPhase.ANSWER,
                    preferSmallForText = preferSmallForText, textNeed = textNeed, maxOutputTokens = outputTokens, rambler = rambler)
                if (!continuing) segment(prepared.history, delta) else
                    AssistantContinuation.run(true, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS, delta) { accepted, sink ->
                        val original = currentCoroutineContext()[AssistantContinuationRoute]?.preparedHistory ?: prepared.history
                        segment(AssistantContinuation.history(original, accepted), sink)
                    }
            } }
        }
        if (provider == ChatProvider.LUMO)
            return ChatProgress.online(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), status) {
                checkAssistantRecoveryTransport()
                ChatRoutingSettings.requireAllowed(context, ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), explicitSend)
                DeviceConnectivity.requireOnline(context, "Lumo")
                // The same captured model owns the wire field and durable reply label.
                val model = LumoModelSettings.get(context)
                replySource(ReplySource.lumo(model))
                continueCaptured(prepared.history, continuing, update) { segmentHistory, segmentUpdate ->
                val wire = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    LumoProtocol.encryptedPayload(segmentHistory, systemPrompt = prepared.systemPrompt,
                        visualSearchPrompt = visualSearchPrompt,
                        allowWebSearch = GhostOnlinePolicy.providerWebSearch(allowWebSearch && !ResearchSettings.filters(context).active), model = model.id)
                }
                LumoTransport.request(wire.payload, wire.crypto, segmentUpdate)
                }
            }
        requireNotNull(record)
        if (!record.enabled) throw IOException("This provider is disabled.")
        if (record.kind == ProviderKind.LOCAL) {
            val files = ImportedLocalModels.files(context, record.localModelId)
                ?: throw IOException("This chat's imported model was removed. Choose another provider explicitly; nothing was sent online.")
            val identity = ImportedLocalModels.identity(context, record.localModelId)
                ?: throw IOException("This chat's imported model was removed. Choose another provider explicitly; nothing was sent online.")
            val prompt = if (visualSearchPrompt) LumoPromptSettings.forRequest(localPhotoPrompt) else localPhotoPrompt
            // Same visible-reply budget and protocol/thinking/decision guard as installed local models.
            val outputTokens = LocalReplyTokenBudget.forRequest(replyPolicy, internalDecision, prompt + "\n" + reminder)
            LocalVisionRuntime.initialize(context)
            return ChatProgress.local(finalAnswer, status) { localAnswer(context, prompt, update, internalDecision, streamAnswer, if (continuing) null else replyPolicy) { delta ->
                val execution = LocalModelExecution.imported(identity,
                    if (internalDecision) LocalModelExecutionPhase.DECISION else LocalModelExecutionPhase.ANSWER)
                replySource(ReplySource.local(provider, record.title, execution))
                localModelUsed(execution)
                currentCoroutineContext().ensureActive()
                suspend fun segment(segmentHistory: List<LumoMessage>, sink: (String) -> Unit): String {
                    val messages = LocalChatInput.messages(segmentHistory, prompt, reminder)
                    return LocalComputeTimingScope.localExecution(execution.phase) {
                        LocalVisionRuntime.generate(files.modelPath, files.projectorPath, prompt, messages,
                            maxOutputTokens = outputTokens, onDelta = sink)
                    }
                }
                if (!continuing) segment(prepared.history, delta) else
                    AssistantContinuation.run(true, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS, delta) { accepted, sink ->
                        segment(AssistantContinuation.history(prepared.history, accepted), sink)
                    }
            } }
        }
        val credential = ProviderRegistry.credential(context, record.id)
        checkAssistantRecoveryTransport()
        return ChatProgress.online(record, status) {
            checkAssistantRecoveryTransport()
            ChatRoutingSettings.requireAllowed(context, record, explicitSend)
            UserOwnedServerConnectivity.requireReachableNetwork(context, record.kind, record.title)
            replySource(ReplySource.online(record))
            continueCaptured(requestHistory, continuing, update) { segmentHistory, segmentUpdate ->
                check(ProviderRegistry.resolve(context, record.id) == record && record.enabled) {
                    "This provider connection changed. The partial reply is kept."
                }
                ChatRoutingSettings.requireAllowed(context, record, explicitSend)
                OnlineProviderTransport.complete(record, credential, segmentHistory,
                    if (visualSearchPrompt) LumoPromptSettings.forRequest(prepared.systemPrompt) else prepared.systemPrompt, segmentUpdate)
            }
        }
        } catch (failure: Throwable) {
            observationFailed = true
            observationTicket?.let { ProviderHealth.fail(provider.key, it, failure) }
            throw failure
        } finally {
            if (!observationFailed) observationTicket?.let { ProviderHealth.succeed(provider.key, it) }
        }
    }
}

internal object LocalChatInput {
    // Match the runtime's supported request bounds before decoding image buffers.
    private const val MAX_MESSAGES = 48
    private const val MAX_IMAGES = 4
    private const val MAX_TEXT_BYTES = 64 * 1024
    private const val MAX_IMAGE_BYTES = 3 * 1024 * 1024

    suspend fun messages(history: List<LumoMessage>, systemPrompt: String, turnReminder: String = ""): List<LocalVisionMessage> {
        currentCoroutineContext().ensureActive()
        AssistantPromptSettings.requireLocalBudget(systemPrompt + turnReminder)
        if (history.isEmpty() || history.size > MAX_MESSAGES || history.last().role != "user")
            throw IOException("This on-device conversation is too long or incomplete. Start a new chat to continue.")
        if (history.any { it.role != "user" && it.role != "assistant" })
            throw IOException("This saved conversation contains an unsupported message.")
        val imageCount = history.sumOf { message -> message.attachments.sumOf { it.images.size } }
        if (imageCount > MAX_IMAGES)
            throw IOException("On-device chats support up to four photos. Start a new chat to use more photos.")
        if (history.any { it.role == "assistant" && it.attachments.any { attachment -> attachment.images.isNotEmpty() } })
            throw IOException("This on-device model cannot read photos attached to assistant messages.")
        val texts = requireTextBudget(history, systemPrompt, turnReminder)
        return history.mapIndexed { index, message ->
            currentCoroutineContext().ensureActive()
            val images = message.attachments.flatMap { attachment -> attachment.images.map { image ->
                currentCoroutineContext().ensureActive()
                if (image.jpeg.length > (MAX_IMAGE_BYTES + 2) / 3 * 4)
                    throw IOException("A photo is too large for the on-device model. Choose a smaller image.")
                val bytes = try { Base64.decode(image.jpeg, Base64.DEFAULT) }
                catch (_: IllegalArgumentException) { throw IOException("A saved photo could not be read. Attach it again.") }
                if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES)
                    throw IOException("A saved photo could not be read. Attach it again.")
                bytes
            } }
            LocalVisionMessage(message.role, texts[index], images)
        }
    }

    /** Shared text-only budget phase; optional evidence checks never decode image bytes. */
    internal fun requireTextBudget(history: List<LumoMessage>, systemPrompt: String,
        turnReminder: String = ""): List<String> {
        AssistantPromptSettings.requireLocalBudget(systemPrompt + turnReminder)
        val texts = history.mapIndexed { index, message ->
            (if (index == history.lastIndex && turnReminder.isNotEmpty()) "$turnReminder\n\n" else "") + chatMessageText(message)
        }
        val textBytes = systemPrompt.toByteArray(Charsets.UTF_8).size.toLong() +
            texts.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
        if (textBytes > MAX_TEXT_BYTES)
            throw IOException("This conversation is too long for the on-device model. Start a new chat or attach a shorter document.")
        return texts
    }
}

/** App-owned location and public-photo cards stay displayed/saved, outside model/helper input.
 * Fresh tools prepare their own query or consented context.
 */
internal fun modelInputHistory(history: List<LumoMessage>): List<LumoMessage> =
    if (history.any(::hasAppOwnedCard)) history.map(::modelInputMessage) else history
private fun appOwnedCard(attachment: LumoAttachment) =
    attachment.name == com.plasticbuild.ripple.maps.AssistantPlaceLookup.DEVICE_LOCATION_ATTACHMENT ||
        VisualAppearanceCard.isCard(attachment) || OnlineEvidenceCard.isCard(attachment)
private fun hasAppOwnedCard(message: LumoMessage): Boolean = message.role == "assistant" && message.attachments.any(::appOwnedCard)
private fun modelInputMessage(message: LumoMessage): LumoMessage = if (hasAppOwnedCard(message))
    message.copy(attachments = message.attachments.filterNot(::appOwnedCard))
else message

internal fun chatMessageText(message: LumoMessage): String = message.text + modelInputMessage(message).attachments.mapNotNull { attachment ->
    attachment.text?.let { "\n\nAttached document (${attachment.name}):\n<reference>\n$it\n</reference>" }
}.joinToString("")
