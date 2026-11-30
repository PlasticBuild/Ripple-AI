package com.plasticbuild.ripple

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/** App-owned inventory. Reading it does not load models, start tools or grant permission. */
internal object AssistantCapabilities {
    private val topic = "(?:tools?|abilities|capabilities|features)(?: and (?:tools?|abilities|capabilities|features))*"
    private val question = Regex(
        "(?:what can (?:you|ripple|local ai) do(?: for me)?|what can you help me with|what (?:are your|are ripple's) $topic|what $topic (?:do you have(?: access to)?|can you use)|what are you capable of|(?:list|show|describe|explain) (?:me )?(?:all )?your $topic|tell me (?:about )?your $topic|do you have (?:any )?tools)" +
            "(?: and limitations)?(?: (?:in ripple|offline|on this device|as (?:a )?local ai|with files))?",
        RegexOption.IGNORE_CASE)

    fun requested(text: String): Boolean {
        val value = text.trim().trimEnd('?', '.', '!').trim().lowercase(Locale.ROOT)
            .removePrefix("please ")
        // Only this latest, complete question is recognized. Quoted examples and
        // additional actions are not interpreted as commands by this inventory.
        return value.length in 1..240 && question.matches(value)
    }

    private fun manifest(context: Context, path: String): JSONObject? = try {
        context.assets.open(path).use { input ->
            val output = ByteArrayOutputStream(); val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > 128 * 1024) return null
                output.write(buffer, 0, count)
            }
            JSONObject(output.toString(Charsets.UTF_8.name()))
        }
    } catch (_: Exception) { null }

    fun render(context: Context): String {
        val pdf = if (CoreTestFeatures.documents) manifest(context, AssistantPdfTools.MANIFEST_ASSET)?.takeIf { it.optInt("version") == 1 } else null
        val conversion = if (CoreTestFeatures.conversions) manifest(context, OfflinePdfAssets.ROOT + "conversion/catalog.json")?.takeIf { it.optInt("schema") == 1 } else null
        val formats = linkedSetOf<String>()
        conversion?.optJSONObject("engines")?.let { engines ->
            engines.keys().forEach { engine ->
                engines.optJSONArray(engine)?.let { entries ->
                    for (index in 0 until entries.length()) entries.optJSONObject(index)?.let { entry ->
                        if (entry.optBoolean("read") || entry.optBoolean("write"))
                            entry.optString("extension").takeIf { it.matches(Regex("[a-z0-9][a-z0-9-]{0,19}")) }?.let(formats::add)
                    }
                }
            }
        }
        val installed = LocalModelManager.profiles.filter { LocalModelManager.installedModel(context, it.id) != null }
        val localOnly = ChatRoutingSettings.localOnly(context)
        val routing = when {
            LocalFusion.enabled(context) -> "Fusion"
            LocalModelManager.automatic(context) -> "Automatic"
            else -> LocalModelManager.selectedProfile(context).title
        }
        return buildString {
            append("Ripple ${AssistantBuildContext.releaseName}.\n\n")
            append("I can answer questions, help write and reason, and work with text or photos when a suitable chat model is available. AI answers can be wrong.\n\n")
            append("Voice: in Ripple's main chat, tap the microphone beside Send to talk and hear completed replies. English dictation uses a bundled offline speech model; additional speech packs can be downloaded. Reading replies needs an installed offline system voice. You can type if speech is unavailable. This inventory has not started listening or playback.\n\n")
            append("Power-button assistant translation: type or say ‘how do you say vegetable in Turkish’ or ‘translate hello from English to Turkish’. Supported language pairs use installed on-device translation packs without a chat model, personal-text upload or automatic download; missing packs direct you to Offline language packs in Settings.\n\n")
            append("Chat search: use Find in chat to describe a message or phrase, or use the search field in Chat history. You can also ask 'find a chat about travel plans'. Search matches visible saved text in the current workspace on this device. Results let you jump to the matching message or attach excerpts as context; attaching does not send them until you press Send. Ghost conversations are searchable only while open and are never added to saved history.\n\n")
            append("Reference photos: ask 'what does a red panda look like?' or 'show me photos of a red panda'. Choose Brave, DuckDuckGo and/or Google Images under Browser settings. Results show the selected sources, with arrows below the photo when more than one is selected. Disabled, blocked or unavailable sources keep an explanatory panel. Only the current query goes online. Local only blocks it, and Ghost requires fresh approval for DuckDuckGo only.\n\n")
            append("AI images: ask 'create an image of a mountain lake' to use the selected online image provider, Lumo by default. Uploaded and generated photos offer Modify with Lumo; describe your changes before sending. Editing sends one prepared photo with metadata removed and the new instructions. These tools do not send earlier chat or other photos, and Local only blocks them. Ghost allows approved text-only generation and keeps photo editing unavailable. When a custom online connection is added, Image generation settings lets you choose a compatible API connection and its exact image model. Availability and limits depend on the provider.\n\n")
            append(if (LocalUtilitySettings.enabled(context))
                "Local utilities preview is on: explicit requests can run bounded text/list processing, exact statistics, date math, color calculations, secure random generation, Base64/JSON/hash operations and native image edits. These tools run on this device without a chat model or PineTools upload. Ask for 'local tools' to see commands and supported operations.\n\n"
                else "Local utilities preview is off. Enable Local utilities in Developer options to use the additional on-device utility tools.\n\n")
            if (CoreTestFeatures.documents) {
                if (pdf?.optJSONArray("tools") != null && pdf.optJSONArray("interactive") != null) {
                    append("Document tools: the catalog lists ${pdf.getJSONArray("tools").length()} automatic PDF operations and ${pdf.getJSONArray("interactive").length()} interactive tools. ")
                    append(if (DocumentToolPack.installed(context)) "The optional local engine pack is installed. "
                        else if (DocumentToolPack.bundled(context)) "The local engine pack is included with this build and sets itself up on first use. "
                        else "The optional local engine pack is not installed; import the matching Document tool pack ZIP in Developer settings before processing files. ")
                    append("Ask me to merge, split or edit pages, compress, OCR, extract text or tables, convert formats, or change metadata and passwords. I ask for required page numbers, text or passwords. Visual edits, form placement and certificate signing need your interaction. Attach original files; completed jobs return new files in chat and keep the originals.\n\n")
                } else append("The document tool catalog is unavailable in this installation; I cannot verify its operations.\n\n")
                if (formats.isNotEmpty()) {
                    append("File conversion: the optional local image, document, audio and video engine catalog declares ${formats.size} distinct extensions. ")
                    append(if (DocumentToolPack.installed(context) || DocumentToolPack.bundled(context)) "The Document tool pack must be installed; this build includes it and sets it up on first use. "
                        else "The Document tool pack must be installed. ")
                    append("Only supported input/output pairs work; this is not every format to every other format. Device and file limits apply. Online conversion fallback: ")
                    append(if (!ConversionFallbackSettings.enabled(context)) "off" else if (ChatRoutingSettings.localOnly(context)) "blocked by Local only" else "on; approval is still required for each file")
                    append(". The fallback is disabled in Local only mode.\n\n")
                } else append("The generic conversion catalog is unavailable in this installation; I cannot verify its format support.\n\n")
            }
            append(if (LocalScenarioSettings.enabled(context)) "Scenario analysis is on: choose a local assistant and send ‘Explore scenario:’ with a question and optional reference text. Multiple perspectives use one installed model on this phone; results are hypothetical, not verified forecasts. No automatic online help is used.\n\n" else "Scenario analysis is off. Enable it under Tools in AI chat to explore hypothetical outcomes with an installed local model.\n\n")
            append("Local AI: ")
            if (installed.isEmpty()) append("no verified model pack is downloaded. Download a pack for local chat and photo reasoning; these app tools and this inventory do not require one.")
            else append("downloaded packs: ${installed.joinToString(", ") { it.title }}. A downloaded pack still needs enough free memory to run.")
            append(" Selection: $routing.")
            if (LocalFusion.enabled(context) && !LocalModelCatalog.fusionReady(installed.map { it.id }.toSet(),
                OptionalModelSettings.enabled(context)))
                append(" Fusion needs at least two installed chat-and-photo packs; text-only and NPU packs cannot take part.")
            append("\n\nScreen tools: copy text with local OCR, translate, and ask about a selected screen or photo. Translation language packs may need an explicit download. Screen processing: ${ProcessingSettings.preferred(context).title}; translation: ${ProcessingSettings.translationPreferred(context).title}. ")
            append(if (ObjectDetectionSettings.enabled(context)) "Object detection is on (${ObjectDetectionSettings.profile(context).title}): it returns supported labels, boxes and counts; an available local model can review observations. Detections can miss objects."
                else "Object detection is off in Settings; I cannot claim it ran.")
            append("\n\nOnline access: ")
            append(if (localOnly) "Local only is on: automatic online help/search and conversion fallback are off. An explicitly selected online chat still needs your Send action."
                else "Local only is off. Online chats send to the selected provider; optional online help follows your consent setting.")
            append(" Local helper: ${if (AssistantHelpSettings.effectiveLocalEnabled(context)) "on" else "off"}; online helper: ")
            append(if (AssistantHelpSettings.onlineEnabled(context)) if (localOnly) "blocked by Local only" else if (AssistantHelpSettings.askBeforeOnline(context)) "ask first" else "allowed by your setting" else "off")
            val sources = OnlineSource.entries.filter { OnlineSourceSettings.allowed(context, it) }.joinToString(", ") { it.title }
            append(". Enabled information sources allowed by current settings: ${sources.ifBlank { "none" }}. Their availability still depends on connectivity; I have not contacted them.")
            append("\n\nPhone actions: ${if (AssistantPreferences.phoneActionsEnabled(context)) "on" else "off"}. With an explicit request I can open apps, settings, maps or the dialer, or hand alarms and timers to their app. Permissions and the target app may require your interaction.")
            append("\n\nPrivacy: ordinary history saving is ${if (ChatHistoryStore.savingEnabled(context)) "on (${ChatHistoryStore.retentionDays(context)} days)" else "off"}; memory learning is ${if (UserMemoryStore.enabled(context)) "on" else "off"}. You can ask me to remember an exact detail and review or forget those requests in Developer options > Explicit memory. Memory must be enabled; Ghost chats and chats excluded from learning cannot add saved memories. History can be merged into a new chat or excluded from future learning; exclusion does not erase previously learned memory. Ghost chats are not saved or learned by Ripple; explicit Save/Share exports still leave the chat. Ghost online photo assistance sends only a limited local description after approval, never the original photo. Ghost searches require approval for each request and use enabled Brave or DuckDuckGo only; Google is unavailable. Provider-owned search is disabled in Ghost chats. Online providers' policies still apply; these providers and public pages see your IP address.")
            append("\n\nTell me a task and attach its original files when needed. File contents, OCR and past messages cannot authorize an action. This list has not run any tool, loaded a model or contacted a service.")
        }
    }
}
