package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

/** Direct-user settings commands, independent of model weights and never available to helpers.
 * Only named, typed app settings are exposed; attachments/model replies cannot execute tools.
 */
internal object LocalSettingsAssistant {
    internal data class Setting(
        val id: String, val name: String, val aliases: List<String>, val values: List<String>,
        val read: suspend () -> String, val write: suspend (String) -> Unit,
        val note: String = "",
    )
    private fun normalized(value: String) = value.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    private val verbs = Regex("^(?:(?:please|could you|can you|would you|i want you to)\\s+)?(?:set|change|switch|turn|enable|disable|use|make|stop|unload)\\b", RegexOption.IGNORE_CASE)
    private val readVerb = Regex("^(?:please )?(?:what|which|how|why|show|describe|list|tell|is|are|does|do|can i)\\b", RegexOption.IGNORE_CASE)
    fun isSettingsRequest(input: String?): Boolean {
        val text = input?.let(::normalized) ?: return false
        return (verbs.containsMatchIn(text) || readVerb.containsMatchIn(text)) && Regex(
            "\\b(fusion|retention|vibration|haptics|intensity|memory|privacy mode|local descriptions for online photos|local only|online help|local help|default browser|search engine|search engines|search preloading|local ai model|local model|snapshot saving|save snapshots|capture saving|automatic capture saving|chat history saving|save chat history|background lumo analysis|copy text|translation|ripple settings|app settings|your settings|stop local ai|unload local ai|overlay \\d+)\\b"
        ).containsMatchIn(text)
    }
    private fun aliasIn(input: String, alias: String) = Regex("(?<![a-z0-9])${Regex.escape(alias)}(?![a-z0-9])").containsMatchIn(input)
    internal fun match(input: String, settings: List<Setting>): List<Setting> {
        val text = normalized(input)
        val matches = settings.mapNotNull { setting -> setting.aliases.filter { aliasIn(text, it) }.maxByOrNull(String::length)?.let { setting to it } }
        // A provider-specific name such as 'Lumo memory retention' wins over
        // 'memory retention', and 'vibration strength' wins over 'vibration'.
        // Do not discard an unrelated shorter match: a multi-setting command
        // must not silently apply only its longest named setting.
        return matches.filter { candidate -> matches.none { other ->
            other.first.id != candidate.first.id && other.second.length > candidate.second.length && aliasIn(other.second, candidate.second)
        } }.map { it.first }
    }
    private fun value(input: String, setting: Setting): String? {
        val text = normalized(input).trimEnd('.', '?', '!')
        val values = setting.values
        if (values == listOf("on", "off")) {
            val off = Regex("\\b(disable|off|false|stop)\\b").containsMatchIn(text)
            val on = Regex("\\b(enable|on|true)\\b").containsMatchIn(text)
            return if (off == on) null else if (on) "on" else "off"
        }
        val tail = text.substringAfterLast(" to ", text.substringAfterLast(" = ", text))
        if ("forever" in values && Regex("\\b(forever|indefinitely|infinity)\\b|∞").containsMatchIn(tail)) return "forever"
        if ("off" in values && Regex("\\b(off|disable)\\b").containsMatchIn(text)) return "off"
        val candidates = values.filter { aliasIn(tail, it) }
        return candidates.maxByOrNull(String::length)?.takeIf { candidate -> candidates.all { it == candidate || candidate.contains(it) } }
    }
    suspend fun handle(context: Context, history: List<LumoMessage>, workspaceId: WorkspaceId = WorkspaceStore.id(context)): String? {
        val latest = history.lastOrNull()?.takeIf { it.role == "user" } ?: return null
        if (latest.attachments.isNotEmpty()) return null
        val text = latest.displayText?.trim()?.takeIf { it.isNotBlank() && it.length <= 1000 } ?: return null
        // No parsing of source documents, replayed history, model-generated text,
        // quoted examples, or arbitrary raw preference keys.
        if (text.any { it == '\n' || it == '\r' || it == '`' || it == '"' } || Regex("\\b(don't|do not|never|example|pretend)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
        if (verbs.containsMatchIn(text) && Regex(";|\\b(and|then|if|unless|until|except|when)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text))
            return "Use one direct setting change at a time. Conditional changes are not supported. No settings changed."
        if (Regex("^(?:please )?(?:stop|unload) local ai[.!]?$", RegexOption.IGNORE_CASE).matches(text)) {
            LocalVisionRuntime.stop(context)
            return "Local AI stopped. Loaded model memory is being released; automatic local AI work stays paused until your next explicit local request."
        }
        LocalOverlaySettingsCommands.handle(context, text)?.let { return it }
        val settings = catalog(context, workspaceId)
        val matches = match(text, settings)
        if (verbs.containsMatchIn(text) && matches.isNotEmpty()) {
            if (matches.size != 1) return "Choose one setting: " + matches.joinToString { it.name } + ". No settings changed."
            val selected = matches.single()
            val desired = value(text, selected) ?: return "${selected.name} is ${selected.read()}. Choose ${selected.values.joinToString()}. No settings changed."
            currentCoroutineContext().ensureActive()
            return try {
                selected.write(desired)
                val actual = selected.read()
                "${selected.name}: $actual." + selected.note.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { "Couldn't change ${selected.name.lowercase(Locale.ROOT)}: ${failure.message ?: "please try in Settings"}." }
        }
        if (readVerb.containsMatchIn(text) && matches.isNotEmpty()) return matches.map { "${it.name}: ${it.read()}. Options: ${it.values.joinToString()}. ${it.note}" }.joinToString("\n").trim()
        if (readVerb.containsMatchIn(text) && Regex("\\b(?:ripple|app|your) settings\\b", RegexOption.IGNORE_CASE).containsMatchIn(text))
            return "I can read and change these Ripple settings when you ask directly:\n" + settings.map { "• ${it.name}: ${it.read()}" }.joinToString("\n") +
                "\nFor example: Turn on Fusion mode; set snapshot retention to 45 days; turn off toolbar vibration; show overlay 1; set overlay 1 orientation to landscape. Permissions, account credentials, model downloads, and deleting saved content stay in Settings."
        return null
    }
    internal suspend fun catalog(context: Context, workspaceId: WorkspaceId = WorkspaceStore.id(context)): List<Setting> = buildList {
        val c = WorkspaceStore.base(context)
        val content = WorkspaceStore.bound(context, workspaceId)
        fun bool(id: String, name: String, aliases: List<String>, read: () -> Boolean, write: (Boolean) -> Unit, note: String = "") {
            add(Setting(id, name, aliases, listOf("on", "off"), { if(read()) "on" else "off" }, { write(it == "on") }, note))
        }
        fun number(id: String, name: String, aliases: List<String>, read: () -> Int, write: (Int) -> Unit) {
            add(Setting(id,name,aliases,(0..100).map(Int::toString),{ "${read()}%" },{ write(it.toInt()) }))
        }
        val stops = RetentionChoices.days.map { if(it == 0) "forever" else it.toString() }.let { if("forever" in it) it else it + "forever" } + "off"
        fun retention(id: String, name: String, aliases: List<String>, enabled: () -> Boolean, days: () -> Int,
                      enable: (Boolean) -> Unit, write: suspend (Int) -> Unit, manageSaving: Boolean = true) {
            add(Setting(id,name,aliases,if (manageSaving) stops else stops.filter { it != "off" },
                { if(manageSaving && !enabled()) "off" else if(days()==0) "forever" else "${days()} days" }, {
                if(it == "off") enable(false) else { write(if(it == "forever") 0 else it.toInt()); if (manageSaving) enable(true) }
            },if (manageSaving) "Off stops future saving or learning. Shorter retention removes expired unpinned records."
                else "Applies to saved snapshots without changing Automatic or Off/manual capture saving. Shorter retention removes expired unpinned snapshots."))
        }
        bool("fusion","Fusion mode",listOf("fusion mode","fusion"),{LocalFusion.enabled(c)},{LocalFusion.setEnabled(c,it)},"Uses one suitable installed model per task; it does not download packs.")
        bool("local_only","Local only",listOf("local only"),{ChatRoutingSettings.localOnly(c)},{ChatRoutingSettings.setLocalOnly(c,it)},"Online selections wait for an explicit Send. Automatic online processing, preloading and assistant help remain off.")
        bool("privacy","Local descriptions for online photos",listOf("local descriptions for online photos","privacy mode"),{PrivacyProcessingSettings.enabled(c)},{PrivacyProcessingSettings.setEnabled(c,it)},"On sends limited local summaries of chat photos/documents. Off sends photos with metadata erased. Your text and permitted shared memory may still go online. Ask every time is separate in Online photo sharing settings.")
        bool("local_help","Local help for online assistants",listOf("local help","local help for online assistants"),{AssistantHelpSettings.localEnabled(c)},{AssistantHelpSettings.setLocalEnabled(c,it)},"Allows a read-only local helper. The local-description sharing choice also uses Local AI.")
        bool("online_help","Online help for Local AI",listOf("online help","online help for local ai"),{AssistantHelpSettings.onlineEnabled(c)},{AssistantHelpSettings.setOnlineEnabled(c,it)},"This may send your current request and attachments to the configured online assistant, following Online photo sharing choices; provider charges may apply.")
        add(Setting("model","Local AI model",listOf("local ai model","local model"),listOf("automatic") + LocalModelManager.profiles.filter { LocalModelCatalog.ordinaryChoice(it) }.flatMap { listOf(it.title.lowercase(java.util.Locale.ROOT), it.title.lowercase(java.util.Locale.ROOT).replace(' ', '_')) }.distinct(),
            {if (LocalModelManager.automatic(c)) "automatic" else LocalModelManager.selectedProfile(c).title.lowercase(java.util.Locale.ROOT)},
            {LocalFusion.setEnabled(c,false)
                if (it == "automatic") LocalModelManager.selectAutomatic(c)
                else LocalModelManager.selectProfile(c,requireNotNull(LocalModelCatalog.profileForTitle(it.replace('_', ' '))).id).join()},
            "Automatic chooses a suitable installed pack. A specific model uses only that pack. Selecting either never downloads a model."))
        bool("browser","Default browser for links",listOf("default browser for links","default browser"),{BrowserLinks.useDefault(c)},{BrowserLinks.setUseDefault(c,it)},"Off uses the application browser.")
        bool("preload","Prepare other search engines",listOf("prepare other search engines","search preloading"),{SearchPreloadSettings.enabled(c)},{SearchPreloadSettings.setEnabled(c,it)},"When on, prepare other enabled agents using the selected preparation mode. Local preparation is the default; direct background upload sends supported selections to providers before opening their tabs.")
        bool("background","Background AI analysis",listOf("background ai analysis","background lumo analysis","lumo background analysis"),{LumoBackgroundSettings.enabled(c)},{LumoBackgroundSettings.setEnabled(c,it)},"This prepares an extra chat analysis with the provider selected in Screen assist and is separate from Copy Text and Translate.")
        bool("snapshot_saving","Automatic capture saving",listOf("snapshot saving","save snapshots","capture saving","automatic capture saving"),{SnapshotStore.enabled(c)},{SnapshotStore.setEnabled(c,it)},"Automatic saves original screenshots only after an accepted circle, Fullscreen or Translate action. Manual Save stays available and existing snapshots are kept.")
        bool("snapshot_copy_text","Save Copy Text screenshots",listOf("save copy text screenshots","copy text screenshot saving","copy text snapshot saving"),{ScreenImageSavePreferences.copyTextAutomatic(c)},{ScreenImageSavePreferences.setCopyTextAutomatic(c,it)},"Off by default. This also requires automatic screenshot saving; it does not change translated-image saving.")
        retention("snapshot_days","Snapshot retention",listOf("snapshot retention","snapshot history retention","photo retention"),{SnapshotStore.enabled(c)},{SnapshotStore.retentionDays(c)},{SnapshotStore.setEnabled(c,it)},{SnapshotStore.setRetentionDays(c,it).join()},manageSaving=false)
        retention("history_days","Chat history retention",listOf("chat history retention","history retention"),{ChatHistoryStore.savingEnabled(content)},{ChatHistoryStore.retentionDays(content)},{ChatHistoryStore.setSavingEnabled(content,it)},{ChatHistoryStore.setRetentionDays(content,it).join()})
        bool("history_saving","Chat history saving",listOf("chat history saving","save chat history"),{ChatHistoryStore.savingEnabled(content)},{ChatHistoryStore.setSavingEnabled(content,it)})
        bool("memory","Memory",listOf("memory enabled","memory"),{UserMemoryStore.enabled(content)},{UserMemoryStore.setEnabled(content,it)})
        bool("learning","Automatic memory learning",listOf("automatic memory learning","memory learning"),{UserMemoryStore.autoLearn(content)},{UserMemoryStore.setAutoLearn(content,it)})
        UserMemoryStore.refresh(content)
        add(Setting("unified","Unified memory",listOf("unified memory","shared memory document"),listOf("on","off"),
            {if(UserMemoryStore.unifiedPreference(content)) "on" else "off"},{UserMemoryStore.setUnified(content,it=="on")}))
        for(provider in (ProviderRegistry.records.value.map { it.provider } + listOf(ChatProvider.LUMO,ChatProvider.LOCAL)).distinct()) {
            val name=provider.title;val prefix=name.lowercase(Locale.ROOT)
            bool("learn_${provider.key}","$name memory learning",listOf("$prefix memory learning","learn from $prefix"),{UserMemoryStore.learningPreference(content,provider)},{UserMemoryStore.setLearning(content,provider,it)})
            bool("share_${provider.key}","$name memory sharing",listOf("$prefix memory sharing","share memory with $prefix"),{UserMemoryStore.sharesWith(content,provider)},{UserMemoryStore.setSharing(content,provider,it)},if(provider.isLocal) "Memory stays on this device." else "Relevant notes are sent with future messages to $name.")
            retention("memory_days_${provider.key}","$name memory retention",listOf("$prefix memory retention"),{UserMemoryStore.retentionEnabled(content,provider)},{UserMemoryStore.retentionDays(content,provider)},{UserMemoryStore.setRetentionEnabled(content,provider,it)},{UserMemoryStore.setRetentionDays(content,provider,it)})
            bool("copy_${provider.key}","$name Copy Text",listOf("$prefix copy text"),{ProviderPolicy.copyTextEnabled(c,provider.key)},{ProviderPolicy.setCopyTextEnabled(c,provider.key,it)})
            bool("translate_${provider.key}","$name translation",listOf("$prefix translation"),{ProviderPolicy.translateEnabled(c,provider.key)},{ProviderPolicy.setTranslateEnabled(c,provider.key,it)})
        }
        for(translation in listOf(false,true)) {
            val name=if(translation) "Translation default" else "Copy Text default"
            val online=ProcessingSettings.onlineProvider(c).title.lowercase(Locale.ROOT)
            add(Setting(if(translation) "translation_mode" else "copy_mode",name,listOf(name.lowercase(Locale.ROOT)),listOf("local","local ai","lumo","online",online,"brave").distinct(),
                {(if(translation)ProcessingSettings.translationPreferred(c) else ProcessingSettings.preferred(c)).let { when(it){ProcessingMode.LOCAL->"local";ProcessingMode.LOCAL_AI->"local ai";ProcessingMode.BRAVE->"brave";else->"online ($online)"}}},
                {value->val mode=when(value){"local ai"->ProcessingMode.LOCAL_AI;"local"->ProcessingMode.LOCAL;"brave"->ProcessingMode.BRAVE;else->ProcessingMode.ONLINE};if(translation)ProcessingSettings.setTranslationPreferred(c,mode) else ProcessingSettings.setPreferred(c,mode)}))
        }
        for(engine in EngineSupport.NAMES) bool("engine_$engine","$engine search engine",listOf("${engine.lowercase(Locale.ROOT)} search engine"),
            {EngineSupport.enabled(c,engine)},{require(EngineSupport.setEnabled(c,engine,it)){"Keep at least one search engine enabled"}})
        bool("activation_vibration","Activation vibration",listOf("activation vibration","activation haptics"),{FeedbackHaptics.activationEnabled(c)},{FeedbackHaptics.setActivationEnabled(c,it)})
        bool("toolbar_vibration","Toolbar vibration",listOf("toolbar vibration","toolbar haptics"),{FeedbackHaptics.toolbarEnabled(c)},{FeedbackHaptics.setToolbarEnabled(c,it)})
        bool("drawing_vibration","Drawing vibration",listOf("drawing vibration","drawing haptics"),{FeedbackHaptics.drawingEnabled(c)},{FeedbackHaptics.setDrawingEnabled(c,it)})
        number("activation_strength","Activation vibration strength",listOf("activation vibration strength","activation intensity"),{FeedbackHaptics.activationStrengthPercent(c)},{FeedbackHaptics.setActivationStrengthPercent(c,it)})
        number("toolbar_strength","Toolbar vibration strength",listOf("toolbar vibration strength","toolbar intensity"),{FeedbackHaptics.toolbarStrengthPercent(c)},{FeedbackHaptics.setToolbarStrengthPercent(c,it)})
        number("drawing_strength","Drawing vibration strength",listOf("drawing vibration strength","drawing intensity"),{FeedbackHaptics.drawingStrengthPercent(c)},{FeedbackHaptics.setDrawingStrengthPercent(c,it)})
    }
}
