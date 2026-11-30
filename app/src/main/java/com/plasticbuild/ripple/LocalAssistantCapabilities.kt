package com.plasticbuild.ripple

import android.content.Context
import java.time.LocalDate

/** Request-time facts about existing handoffs, not a new network or model tool. */
internal data class LocalAssistantAccess(
    val searchDestinations: List<String>,
    val onlineAssistants: List<String>,
    val additionalAssistants: Int,
    val onlineHelper: String?,
    val automaticHelper: Boolean,
    val localOnly: Boolean,
    val deviceDate: LocalDate,
    val informationSources: List<String> = emptyList(),
    val preferPrivacy: Boolean = true,
    val objectDetector: Boolean = true,
    val connectivity: ConnectivitySnapshot? = null,
)

internal object LocalAssistantCapabilities {
    private const val MAX_ASSISTANTS = 4
    internal const val REMINDER_MARKER = "Ripple request context"
    private val TOOL_CONTEXT = Regex("\\b(?:tools?|maps?|gps|locations?|nearby|near me|online|browsers?|browse|search|sources?|" +
        "google|brave|duckduckgo|lumo|images?|photos?|pictures?|look like|objects?|detector|detection|bentopdf|pdf|airplane|offline|internet|wi[ -]?fi|flight mode|harita|konum|araç|çevrimiçi|arama)\\b|\\bwhat can you do\\b", RegexOption.IGNORE_CASE)
    // Only a direct question about this assistant's ability to operate qualifies.
    // A quoted sentence, explanation or editing task mentioning offline AI must
    // continue through ordinary chat with its exact user question intact.
    private val OFFLINE_QUESTION = Regex(
        "^(?:(?:can|do|does|will|would|is|are)|how (?:do|does|will))\\s+" +
            "(?:you|ripple|(?:(?:the|my|this) )?local ai|(?:(?:the|my|this) )?(?:ai|assistant|app))\\s+" +
            "(?:still\\s+)?(?:be able to |able to )?(?:work|run|function|respond|answer(?: questions)?|help(?: me)?)\\s+" +
            "(?:(?:when|while|if) (?:(?:my|the|this) (?:phone|device) (?:is|has|goes into) )?|while )?" +
            "(?:offline|(?:in )?(?:airplane|flight) mode|without (?:wi[ -]?fi|(?:an? )?internet(?: connection)?)|no internet(?: connection)?)" +
            "(?: and (?:offline|without (?:wi[ -]?fi|internet)))?\\s*[?!.]*$", RegexOption.IGNORE_CASE)
    private val CAPABILITY_QUESTION = Regex(
        "^(?:please\\s+)?(?:what are you able to do|what can you (?:do|help with)|" +
            "which functions can you help with|what (?:tools|functions|features|capabilities) do you (?:have|support)|" +
            "what tools (?:do|can) you use|which tools are available|" +
            "what are your (?:tools|functions|features|capabilities))\\s*[?!.]*$", RegexOption.IGNORE_CASE)

    // complete() resolves the current provider first, refreshing this registry from disk.
    // Listing metadata does not read credentials, start a model, or contact a provider.
    fun access(context: Context, provider: ChatProvider, deviceDate: LocalDate = LocalDate.now()): LocalAssistantAccess {
        val online = ProviderRegistry.records.value.filter { it.enabled && it.kind != ProviderKind.LOCAL }
        val helper = online.firstOrNull { it.id == AssistantHelpSettings.onlineProvider(context).key }
        return LocalAssistantAccess(
            searchDestinations = EngineSupport.orderedNames(context).filter {
                it in setOf(AskBraveBrowser.NAME, "Google") && EngineSupport.enabled(context, it)
            },
            onlineAssistants = online.take(MAX_ASSISTANTS).map { it.title },
            additionalAssistants = (online.size - MAX_ASSISTANTS).coerceAtLeast(0),
            onlineHelper = helper?.title,
            automaticHelper = helper != null && ChatRoutingSettings.automaticOnlineHelp(context, provider),
            localOnly = ChatRoutingSettings.localOnly(context), deviceDate = deviceDate,
            informationSources = OnlineSourceSettings.plan(context).map { it.title },
            preferPrivacy = OnlineSourceSettings.preferPrivacy(context),
            objectDetector = ObjectDetectionSettings.enabled(context),
            connectivity = DeviceConnectivity.read(context),
        )
    }

    fun append(context: Context, provider: ChatProvider, original: String, question: String = ""): String =
        if (provider.isLocal) original + "\n\n" + instruction(access(context, provider), CurrentInformationIntent.needsSources(question)) else original

    /** A standalone question about the app's tools needs metadata, not inference.
     * Called only from the validated primary chat entry; it cannot start a tool,
     * read attachments, grant consent or supply a private helper/preload answer.
     */
    internal fun capabilityReply(context: Context, record: ProviderRecord, history: List<LumoMessage>,
        visualSearch: Boolean): String? {
        if (!record.enabled || record.kind != ProviderKind.LOCAL || visualSearch) return null
        val latest = history.lastOrNull()?.takeIf { it.role == "user" && it.attachments.isEmpty() } ?: return null
        val visible = latest.displayText?.takeIf { it == latest.text && it.length in 1..250 && it.none(Char::isISOControl) }
            ?: return null
        if (OFFLINE_QUESTION.matches(visible.trim()))
            return offlineReply(DeviceConnectivity.read(context))
        if (!CAPABILITY_QUESTION.matches(visible.trim())) return null
        return capabilityReply(access(context, record.provider), AssistantHelpSettings.askBeforeOnline(context))
    }

    internal fun capabilityReply(access: LocalAssistantAccess, askBeforeOnline: Boolean): String = buildString {
        access.connectivity?.let {
            append("Installed Local AI, OCR and offline speech work without internet. ")
            append(when { it.internet == false -> "Android reports no internet-capable connection."
                it.validated == true -> "Android reports a validated connection; service access can vary."
                it.internet == true -> "Android reports an internet-capable connection; service access is unverified."
                else -> "Current network state is unverified." })
            append("\n\n")
        }
        append("Device date, time and time zone are available offline.\n\n")
        append("Chat search finds visible messages in the current workspace locally. Find in chat jumps to a message; Chat history search can jump to a saved chat or attach excerpts as an unsent reference.\n\n")
        append("For public reference photos, ask 'what does a red panda look like?' or 'show me photos of a red panda'. Browser settings selects Brave, DuckDuckGo and/or Google Images; arrows appear for multiple sources. Unavailable sources are labeled; Local only blocks this lookup.\n\n")
        append("AI images use an online tool, Lumo by default: ask 'create an image of a mountain lake'. Photos offer Modify with Lumo for a new edit instruction. Only the new prompt or selected prepared photo is sent after online/photo-sharing approval. Custom online connections reveal an image-generation provider/model setting. Local only blocks these tools; Ghost permits approved text-only generation and blocks photo editing.\n\n")
        append("Maps for place searches and current-location cards; a fix needs your approval and Android location permission. ")
        append("Weather uses approved approximate location and an online forecast.\n\n")
        append("With Phone actions enabled, explicit alarms/timers open Clock. Check Clock to confirm; ambiguous times need clarification and unsupported dates/repeats need Clock.\n\n")
        if (CoreTestFeatures.documents) append("PDF editor is local: extract, delete, reorder, rotate or merge pages, or add quoted text. Results have Open, Save and Share; originals are unchanged. Rewriting text, redaction, compression, signatures, passwords and forms are unsupported.\n\n")
        append(if (access.objectDetector) "Object detector runs locally without a language model: attach one photo for boxes, supported labels and counts. It works in Local only and may miss objects.\n\n"
            else "Object detector is off in Settings. Enable it to obtain local boxes, supported labels and counts from one attached photo.\n\n")
        if (access.localOnly) {
            append("Local only is on: online text searches, place lookups, live weather and online helpers are paused. ")
            append("Showing your current location still works with permission. You can prepare an online chat and press Send to approve that turn.\n\n")
        } else {
            append("Available text sources: ")
            append(access.informationSources.joinToString(", ", transform = ::label).ifEmpty { "none enabled" })
            append(".\n")
        }
        append("Configured online helper: ")
        append(access.onlineHelper?.let(::label) ?: "none")
        append(".")
        if (!access.localOnly && access.onlineHelper != null) {
            append(if (access.automaticHelper) " Automatic online help is on." else " Automatic online help is off; ask for an online lookup explicitly.")
            append(if (askBeforeOnline) " Online help requires your approval." else " Always allow for online help is enabled.")
        }
        append(" Service reachability is not guaranteed.\n\nNo search, location fix or AI helper was run for this description.")
    }

    internal fun offlineReply(state: ConnectivitySnapshot): String = buildString {
        append("Yes. An installed Local AI model works on your phone in airplane mode and without Wi-Fi or internet. Local OCR, object detection and bundled offline speech also work offline. ")
        append("Downloading a missing model, online AI, live searches, Maps place lookup and fresh weather need internet and their usual approval. ")
        append(when { state.airplane == true && state.internet == true -> "Airplane mode is on, but Android reports an internet-capable connection; Wi-Fi can stay enabled in airplane mode."
            state.internet == false -> "Android currently reports no internet-capable connection. I can help with local reasoning or your supplied files, and online tasks can wait until you reconnect."
            state.internet == true -> "Android currently reports an internet-capable connection; individual services can still be unavailable."
            else -> "I couldn't verify this phone's current network state." })
    }

    /** App-owned request context for native input, never saved or displayed chat.
     * Call only for primary chat/decision requests, not structured screen tasks,
     * helpers, preloads or final rewrites. Tool dispatch and approval remain app-owned.
     */
    fun turnReminder(context: Context, provider: ChatProvider, question: String? = null): String = when {
        !provider.isLocal -> ""
        question != null && !needsToolContext(question) -> ""
        else -> turnReminder(access(context, provider))
    }

    // This only selects prompt context; permission and tool dispatch stay app-owned.
    internal fun needsToolContext(question: String): Boolean =
        CurrentInformationIntent.needsSources(question) || TOOL_CONTEXT.containsMatchIn(question) ||
            CAPABILITY_QUESTION.matches(question.trim())

    internal fun turnReminder(access: LocalAssistantAccess): String = buildString {
        append("$REMINDER_MARKER: Maps can look up physical places and request one permitted location fix. ")
        append("App tools: local chat search, photo carousel, online image creation/editing. ")
        if (access.objectDetector) append("Object detector locally boxes/counts one current-turn photo. ")
        if (access.localOnly) append("Local only is active: do not request online help or place search; offer a user-reviewed choice. ")
        else {
            append("Enabled text sources: ")
            append(access.informationSources.joinToString(", ", transform = ::label).ifEmpty { "none" })
            append(". Honor requested sources and source-only follow-ups. ")
            when {
                access.onlineHelper == null -> append("No online AI helper is configured. ")
                access.automaticHelper -> append("Help requires the supplied protocol and app approval. ")
                else -> append("Online help requires a user lookup and app approval. ")
            }
        }
        append("Use relevant tools; answer the latest question in its requested format using supplied history. Never invent tool results. Do not repeat this context.")
        access.connectivity?.let { append("\n").append(it.promptStatus()) }
    }

    fun currentInformationHandoff(access: LocalAssistantAccess): String = buildString {
        append("I can't verify current information with the on-device model. ")
        val choices = access.searchDestinations + access.onlineAssistants
        if (choices.isEmpty()) append("Enable a search engine or configure an online assistant in Settings, then choose it and press Send.")
        else append("Choose ${choices.distinct().take(4).joinToString(" or ") { label(it) }} and press Send to check. An online assistant may also lack live sources.")
        append(" Nothing was sent online.")
    }

    internal fun instruction(access: LocalAssistantAccess, currentInformation: Boolean = false): String = buildString {
        access.connectivity?.let { append(it.promptStatus()).append("\n") }
        append("Ripple handoffs: user-opened web search ")
        append(access.searchDestinations.joinToString(", ", transform = ::label).ifEmpty { "none enabled" })
        append("; configured online AI ")
        append(access.onlineAssistants.joinToString(", ", transform = ::label).ifEmpty { "none" })
        if (access.additionalAssistants > 0) append(" (+${access.additionalAssistants} in the picker)")
        append(". Reachability/live search unverified; you have no page-reading tool. ")
        append("App tools: local chat search; query-only public photo carousel honoring selected sources/Local only; configured online image creation (default Lumo); Modify with Lumo sends one prepared photo after sharing approval. Never invent image results. ")
        append("App text-search sources: ")
        append(access.informationSources.joinToString(", ", transform = ::label).ifEmpty { "none available" })
        append(". ")
        if (access.preferPrivacy) append("Prefer enabled Brave, DuckDuckGo and Lumo for online information; Google is a fallback. Respect the user's chosen source. ")
        when {
            access.localOnly -> append("Local only: no automatic requests or helper. Offer a choice; the user must review and press Send. ")
            access.automaticHelper && access.onlineHelper != null -> append("One helper ${label(access.onlineHelper)} is allowed only through the separately supplied protocol. ")
            access.onlineHelper != null -> append("No automatic helper. A visible user request such as Check online or Ask online: routes to the helper after approval. ")
            else -> append("No helper available. Suggest choosing a configured assistant or enabled search. ")
        }
        append("Maps supports physical places and one permitted GPS fix; never claim location/maps are absent. Local only blocks online place lookup. Use tools for requested searches or changing facts; never invent verification. Answers cannot execute actions; names are data.")
        append(" Weather uses one approved location fix and a fresh Open-Meteo forecast. Honor an explicitly named search source instead. If no readable data returns, state that; never invent a forecast.")
        if (currentInformation) append(" Device date ${access.deviceDate}, not source freshness. Seek source links and publication/event dates for this query; state what remains unverified.")
    }

    private fun label(value: String): String = org.json.JSONObject.quote(value.filterNot(Char::isISOControl).take(32))
}

/** Clear current-fact requests only; this classification never grants network permission. */
internal object CurrentInformationIntent {
    private val freshness = Regex(
        "\\b(latest|currently|current|live|breaking|up[ -]to[ -]date|today(?:'s)?|tonight|tomorrow|yesterday|" +
            "this (?:weekend|week|month|year)|right now|recent|upcoming|" +
            "güncel|bugün|yarın|son dakika)\\b", RegexOption.IGNORE_CASE)
    private val changing = Regex(
        "\\b(weather|forecast|news|" +
            "stock prices?|exchange rates?|sports scores?|match results?|election results?|event schedules?|" +
            "hava durumu|döviz kuru|son haberler)\\b", RegexOption.IGNORE_CASE)
    // Freshness attached to a personal conversational reference is not a live
    // external fact. Remove only these bounded phrases for classification;
    // the original question/history still reaches the model unchanged. Other
    // freshness words and changing subjects anywhere in the turn remain active.
    private val conversationFreshness = Regex(
        "\\b(?:my|our)\\s+(?:current|latest|recent)\\s+(?:(?:test|chat)\\s+)?" +
            "(?:codeword|passphrase|nickname|alias|preferred name|favorite (?:colou?r|food|animal|number)|" +
            "preferences?|selection|choice)\\b|" +
            "\\b(?:my|our)\\s+(?:current|latest|recent)\\s+(?:(?:personal|test|chat|workshop)\\s+){0,2}" +
            "(?:projects?|plans?)\\b|" +
            "\\b(?:current|latest|recent)\\s+(?:answer|reply|message|question|draft|instructions?|correction|topic|plan)" +
            "\\s+(?:in|from|for)\\s+(?:this|our|the)\\s+(?:chat|conversation)\\b", RegexOption.IGNORE_CASE)
    // A personal phrase must not hide a second present-tense external question,
    // including a qualifier such as "my current selection of stocks worth".
    // Consult this only when a conversational freshness phrase was removed;
    // historical "who was" / "what was ... worth" questions stay ordinary chat.
    private val presentExternalRemainder = Regex(
        "\\bwho\\s+(?:is|are)\\s+(?:the\\s+)?(?:[\\p{L}.-]+\\s+){0,3}(?:president|prime minister|ceo)\\b|" +
            "\\b(?:what is|what's|how much (?:is|are))\\b.{0,80}\\b(?:stocks?|shares?|portfolio|bitcoin)" +
            "\\b.{0,30}\\b(?:worth|valued|priced)\\b", RegexOption.IGNORE_CASE)
    private val transform = Regex("^(?:please\\s+)?(?:translate|transcribe|copy|extract|ocr|read aloud|çevir|tercüme et)\\b", RegexOption.IGNORE_CASE)
    private val explanation = Regex("^(?:please\\s+)?(?:explain|define|how (?:does|do|is|are)|why (?:does|do|is|are)|what (?:causes|is the meaning of|is the definition of))\\b", RegexOption.IGNORE_CASE)
    private val stableMeaning = Regex("\\b(?:electric(?:al)? current|current (?:in a circuit|in electricity)|weather (?:works|forms)|forecast(?:s|ing)? (?:work|works))\\b", RegexOption.IGNORE_CASE)
    private val definition = Regex("^(?:what (?:is|are) (?:the )?(?:weather|a weather forecast|forecasts?|news|electric(?:al)? current)\\s*[?.!]?|what does .+ mean\\s*[?.!]?|what is (?:the )?(?:difference|relationship) between .+)$", RegexOption.IGNORE_CASE)
    private val referenceQuestion = Regex("(?:^(?:please\\s+)?(?:summari[sz]e|read|describe|explain)\\b|\\b(?:what does|what did|according to|in (?:this|the|my)))", RegexOption.IGNORE_CASE)
    private val referenceSubject = Regex("\\b(?:attach(?:ed|ment)?|document|article|photo|picture|screenshot|text|passage|report|image|quotation|quote)\\b", RegexOption.IGNORE_CASE)

    // Inline reference scope is deliberately narrower than a general "fictional" exception.
    // Only an explicit leading facts-only transformation may treat these static section labels
    // as reference data. Every other weather/current subject and verification request remains active.
    private val inlineFacts = Regex(
        "^(?:please\\s+)?(?:use\\s+(?:only|solely)|work\\s+(?:only|solely)\\s+with)\\s+" +
            "(?:(?:the|these|following)\\s+)?(?:invented|fictional|hypothetical|supplied|provided|given)\\s+(?:facts|details|data)\\b",
        RegexOption.IGNORE_CASE)
    private val referenceTransform = Regex("\\b(?:write|draft|summari[sz]e|describe|explain|organize|rewrite|calculate|compute|compare|create)\\b", RegexOption.IGNORE_CASE)
    private val verification = Regex("\\b(?:verify|verification|fact[ -]?check(?:ing)?|confirm|validate|research|look\\s+up|search|check)\\b", RegexOption.IGNORE_CASE)
    private val staticWeatherLabel = Regex("\\bweather\\s+(?:backup|contingency)(?:\\s+plan)?\\b", RegexOption.IGNORE_CASE)

    private fun changingSubject(value: String): String =
        if (inlineFacts.containsMatchIn(value) && referenceTransform.containsMatchIn(value) &&
            !verification.containsMatchIn(value)) staticWeatherLabel.replace(value, "") else value

    fun needsSources(question: String, suppliedReference: Boolean = false): Boolean {
        val value = question.take(16000).trim().removePrefixIgnoreCase("Ask online:").trim()
        if (LocalDeviceTime.canReasonFromClock(question)) return false
        if (value.isEmpty() || transform.containsMatchIn(value) || definition.matches(value)) return false
        if (suppliedReference && referenceQuestion.containsMatchIn(value) && referenceSubject.containsMatchIn(value)) return false
        if (stableMeaning.containsMatchIn(value) && !Regex("\\b(today|latest|now)\\b", RegexOption.IGNORE_CASE).containsMatchIn(value)) return false
        val external = conversationFreshness.replace(value, "")
        val mixedExternal = external != value && presentExternalRemainder.containsMatchIn(external)
        if (explanation.containsMatchIn(value) && !freshness.containsMatchIn(external) && !mixedExternal) return false
        return freshness.containsMatchIn(external) || changing.containsMatchIn(changingSubject(value)) || mixedExternal
    }

    fun question(history: List<LumoMessage>): String? {
        val latest = history.lastOrNull()?.takeIf { it.role == "user" } ?: return null
        val visible = latest.displayText?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val supplied = history.any { it.role == "user" && it.attachments.any { attachment ->
            attachment.images.isNotEmpty() || !attachment.text.isNullOrBlank()
        } }
        return visible.takeIf { needsSources(it, supplied) }
    }

    private fun String.removePrefixIgnoreCase(prefix: String): String = if (startsWith(prefix, true)) substring(prefix.length) else this
}
