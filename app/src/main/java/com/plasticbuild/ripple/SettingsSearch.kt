package com.plasticbuild.ripple

import java.text.Normalizer
import java.util.Locale

internal data class SettingSearchEntry(val id: String, val category: String, val section: String,
    val title: String, val detail: String, val aliases: String = "")

/** Static metadata only: typing in Settings must not construct views, load models or read histories. */
internal object SettingsSearch {
    val entries = listOf(
        SettingSearchEntry("reliability", "reliability", "status", "Reliability & agent status", "Activation, connectivity, local loading and observed agent requests", "failure timeout accessibility overlay network authentication rate limit status"),
        SettingSearchEntry("backups", "backups", "backups", "Backup & restore", "Export or import chat/snapshot history and settings", "about backup restore export import upload download zip chats snapshots history settings"),
        SettingSearchEntry("aitools", "tools", "overview", "AI tools", "Tool settings, availability and local or online requirements", if (CoreTestFeatures.documents) "tool tools assistant utilities document pdf photo translation info settings" else "tool tools assistant utilities photo translation info settings"),
        SettingSearchEntry("documenttools", "tools", "overview", "Document tools", "Edit and convert supported files in chat, then save the returned result", "pdf word sign annotate rotate split merge file office offline local online tools"),
        SettingSearchEntry("documentpack", "tools", "documentpack", "Document tool pack", "Import or remove the optional local PDF and conversion engines to save space", "document pdf tools uninstall remove install import pack zip storage free space local offline file conversion"),
        SettingSearchEntry("scenarios", "tools", "scenarios", "Scenario analysis", "Explore possible outcomes on your phone with your local model", "scenario simulation perspectives what if rust offline private"),
        SettingSearchEntry("taskplans", "tools", "taskplans", "Multi-request plans", "Follow a list of Local AI requests and ask for missing details", "multiple requests tasks orchestration workflow ordered list plans developer assistant"),
        SettingSearchEntry("object_detection", "assistant", "models", "Object detection", "Find common objects on-device and support Local AI image analysis", "photo vision detector objects boxes count offline efficientdet"),
        SettingSearchEntry("setup", "preferences", "", "Review preference setup", "Review the choices offered on first launch", "defaults initial onboarding wizard skip"),
        SettingSearchEntry("overlays", "activation", "overlays", "Activate overlay", "Position, size, gestures and screen profiles", "activation overlays long press hold home button double tap trigger orientation landscape portrait foldable inner outer display navigation toolbar width dpi launch delay duration seconds timing"),
        SettingSearchEntry("processing", "processing", "processing", "Copy Text and Translate", "Defaults for new captures; tool choices last for one capture", "ocr text recognition processing default language translation lumo brave offline online wifi cellular"),
        SettingSearchEntry("engines", "search", "engines", "Search engines", "Reorder engines; the first enabled engine starts Circle to Search", "google lumo local ai brave ai research browser search reorder custom website own add url template homepage starts first initial default engine circle to search"),
        SettingSearchEntry("online_edit_compatibility", "developer", "editcompatibility", "Online edit compatibility prompt", "Optional hidden reminder when regenerating edited messages online", "edit regenerate revised message online custom compatibility hidden reminder forget superseded later context fallback"),
        SettingSearchEntry("source_patterns", "developer", "patterns", "Search-page compatibility", "Manually update search-page matching from a configured HTTPS feed", "source patterns updates pattern updater update feed url website rules matching version reset bundled manual diagnostics developer"),
        SettingSearchEntry("debugmode", "developerai", "debugmode", "Debug mode", "Record limited app diagnostics and review an export before sharing", "debug debugging diagnostic diagnostics logs logging issue report recording developer"),
        SettingSearchEntry("enhancedthinking", "developer", "enhancedthinking", "Enhanced thinking display", "Show high-level live app and tool activity while a response is being prepared", "developer enhanced thinking display live activity tool progress status"),
        SettingSearchEntry("localstreaming", "developerai", "localstreaming", "Stream local answers", "Show local answer words as they are generated; on by default", "stream streaming token words local ai response progressive dev developer"),
        SettingSearchEntry("localreplylimit", "developerai", "localreplylimit", "Local reply length", "Limit ordinary local replies to 300 characters by default; Thinking in the chat model menu uses the longer allowance", "response reply character limit short concise thinking model picker"),
        SettingSearchEntry("thinkingdefault", "chatbehavior", "thinkingdefault", "Thinking mode by default", "Keep a saved preference for longer answers on supported local models", "thinking default saved persistent longer local ai replies answers model menu"),
        SettingSearchEntry("chatautofollow", "overlayfx", "chatautofollow", "Follow chat replies", "Choose automatic reply scrolling or scroll only when you send a new message", "scroll auto scroll autoscroll auto follow follow replies streaming bottom send message chat"),
        SettingSearchEntry("vulkancompute", "developerai", "vulkancompute", "Show Vulkan compute", "Show experimental Vulkan and Automatic alongside the default Rust CPU backend", "local model compute gpu backend rust cpu vulkan automatic performance"),
        SettingSearchEntry("npucompute", "developerai", "npucompute", "NPU compute", "Direct Hexagon language generation on supported SM8750 phones; legacy runtime storage", "npu qualcomm hexagon hardware acceleration sm8750 snapdragon 8 elite compatible compatibility remove local compute automatic"),
        SettingSearchEntry("localbenchmark", "developerai", "localbenchmark", "Local model benchmark", "Measure installed packs on CPU, Vulkan and supported NPU engines with fixed synthetic input", "benchmark speed test measure tokens per second ranking rank fastest engine cpu vulkan npu hexagon local model performance developer"),
        SettingSearchEntry("chattopfade", "overlayfx", "chattopfade", "Chat top fade", "Adjust how messages fade beneath the heading and controls", "chat fade fading opacity top header ripple logo name gear slider appearance"),
        SettingSearchEntry("showlocalmodel", "developer", "showlocalmodel", "Show local model", "Show the exact active local task-router or answer model and revision", "developer local model display exact identity filename quantization revision automatic task router answer"),
        SettingSearchEntry("automatictaskrouting", "assistant", "models", "Automatic task routing", "Choose Fast or an approved online AI to interpret Automatic local requests", "local ai automatic task router routing tasking fast smallest online assistant ask brave consent prepass latency single model small pack"),
        SettingSearchEntry("browser", "search", "browser", "Use default browser for search links", "Chat links stay in Ripple with separate cookies for each chat", "brave webview embedded open internet webpages cookies chat isolated profile"),
        SettingSearchEntry("imagesearch", "tools", "imagesearch", "Image search sources", "Choose one or more photo sources for chat", "pictures reference photos appearance carousel duckduckgo duck duck go google images browser search search browser"),
        SettingSearchEntry("browsercookies", "search", "browserprivacy", "Save first-party cookies", "Off by default; website sign-ins stay on this device separately for each chat", "cookies cookie saving browser privacy websites preferences remember login signed in isolated profiles third party"),
        SettingSearchEntry("clearbrowsercookies", "search", "browserprivacy", "Clear saved chat cookies", "Remove website sign-ins from normal chats without deleting messages", "delete erase remove cookie cookies browser log out sign out website data chat privacy"),
        SettingSearchEntry("adblock", "search", "browserprivacy", "Block ads and trackers", "Block common ads in Ripple's browser; third-party cookies stay blocked", "adblock ad blocker tracking trackers cookies privacy browser advertising third party"),
        SettingSearchEntry("onlinetelemetry", "search", "browserprivacy", "Block known telemetry", "On by default; block known analytics endpoints in Ripple's online searches and AI connections", "telemetry metrics analytics diagnostics statistics tracking measurement Google online network privacy"),
        SettingSearchEntry("googlesessions", "search", "browserprivacy", "Fresh Google search sessions", "Google searches started in Ripple use temporary sessions separate from normal chats", "Google search session reset clear temporary cookies per query Lens image CAPTCHA privacy"),
        SettingSearchEntry("adblockretry", "search", "browserprivacy", "Automatically retry failed pages", "Retry once without page ad blocking after a blocked-resource load failure", "adblock fallback compatibility blocking broken page reload retry automatic browser"),
        SettingSearchEntry("theme", "appearance", "theme", "Interface theme", "Classic Glass, Prismatic Glass, Mineral, Graphite or Paper; match system, light or dark", "appearance design material you colors colour wheel hue saturation brightness palette wallpaper dynamic custom accent hex ocean sky teal forest violet rose tangerine gold matte graphite paper light dark match system glass prism lens"),
        SettingSearchEntry("blur", "appearance", "blur", "Blur", "Adjust blur behind transparent windows; 0 keeps current appearance", "background blur frosted glass transparency window amount radius"),
        SettingSearchEntry("font", "appearance", "theme", "App font", "Choose an offline font for Ripple and its logo name", "font typography typeface system Orbitron Oxanium Bold Google Sans Ripple Facet Mono JetBrains Mono Space Grotesk Inter IBM Plex Atkinson Hyperlegible"),
        SettingSearchEntry("labels", "appearance", "navigation", "Home navigation labels", "Show names below History, Chat and Snapshots", "appearance icons main bar hide names navigation"),
        SettingSearchEntry("appicon", "appearance", "navigation", "App icon", "Ripple, Liquid splash or Classic search", "appearance launcher logo icon previous theme material you"),
        SettingSearchEntry("animations", "appearance", "animations", "Enable animations", "Master switch for interface transitions and decorative motion", "background ripple motion alive movement reduce animation battery"),
        // Build 60: overlay effects are Appearance settings (no longer Developer options).
        SettingSearchEntry("ctsripple", "overlayfx", "ctsripple", "Circle to Search ripple", "Optional ripple entrance; reduced motion always takes priority", "CTS ripple animation edge haze screen entrance overlay effects"),
        SettingSearchEntry("ctsedge", "overlayfx", "ctsripple", "Circle to Search edge lighting", "Optional colored lighting around the capture", "CTS haze glow edge lighting circle search overlay effects"),
        SettingSearchEntry("assistantripple", "overlayfx", "ctsripple", "Assistant ripple", "Optional center wave when summoning the assistant", "assistant summon centerwave ripple animation overlay effects"),
        SettingSearchEntry("assistantedge", "overlayfx", "ctsripple", "Assistant edge lighting", "Optional colored lighting around the assistant", "assistant summon haze glow edge lighting overlay effects"),
        SettingSearchEntry("ctsripplespeed", "overlayfx", "ctsripplespeed", "Ripple speed", "Shared CTS and assistant ripple duration in milliseconds", "cts ripple speed circle to search assistant animation duration milliseconds ms haze"),
        SettingSearchEntry("edgeintensity", "overlayfx", "ctsripplespeed", "Edge lighting intensity", "Adjust the strength of CTS and assistant edge lighting", "brightness opacity intensity haze edge glow percent"),
        SettingSearchEntry("rippleintensity", "overlayfx", "ctsripplespeed", "Ripple intensity", "Adjust the strength of CTS and assistant ripples", "brightness opacity intensity ripple wave percent"),
        SettingSearchEntry("edgebreathing", "overlayfx", "ctsripplespeed", "Steady edge lighting", "A quiet outline while you read and select", "breathing pulse pulsing edge lighting outline haze animation"),
        SettingSearchEntry("edgebreathingspeed", "overlayfx", "ctsripplespeed", "Edge lighting motion", "Edges stay still; the entrance ripple has a separate speed", "breath breathing speed uneven perimeter edge lighting outline haze pulse milliseconds ms duration"),
        SettingSearchEntry("overlayeffectcolors", "overlayfx", "ctsripplespeed", "Follow app colors for overlay effects", "Link CTS and assistant effects to app colors, or choose an independent effect accent", "overlay effect colors colour custom accent hex tint link material you ripple edge haze assistant circle search wheel"),
        SettingSearchEntry("chatbackground", "appearance", "motion", "Home background motion", "Animate the selected theme across Chat, History and Snapshots; follows Enable animations", "animation animated background ripple moving chat motion battery"),
        SettingSearchEntry("optionalmodels", "developer", "optionalmodels", "Show optional models", "Show High Quality, Max Quality and Qwen text packs in model choices", "optional larger local ai models high max quality qwen text ram memory developer visibility hidden"),
        SettingSearchEntry("explicitmemory", "developer", "explicitmemory", "Explicit memory", "Review and forget things you asked Ripple to remember", "remember remembered saved requests notes facts user memory developer"),
        SettingSearchEntry("keepghost", "chatbehavior", "keepghost", "Keep Ghost mode on", "Use Ghost for new chats and app restarts", "private privacy ghost mode keep persistent default new chat restart preferences"),
        SettingSearchEntry("pdfocr", "tools", "pdfocr", "PDF OCR engine", "Use PDF Tesseract or Circle to Search text recognition for PDFs", "document searchable pdf ocr engine tesseract screen recognition balanced quality developer"),
        SettingSearchEntry("oledblack", "appearance", "theme", "AMOLED black", "Use a true black background in dark mode; on by default", "amoled oled pure black dark appearance theme battery"),
        SettingSearchEntry("curvedpages", "appearance", "motion", "Curved page transitions", "Curved perspective while swiping History, Chat and Snapshots; follows Enable animations", "radial bend cylinder curved page swipe pager history snapshot transition motion"),
        SettingSearchEntry("phone", "assistant", "phone", "Default phone assistant", "System assistant gestures and phone actions", "power button home hold side key alarms timers maps clock"),
        SettingSearchEntry("backgroundresponse", "chatbehavior", "backgroundresponse", "Finish responses in background", "Allow a submitted response to continue briefly with a Stop notification", "background continue finish response task leaving pause battery notification"),
        SettingSearchEntry("ai_location", "maps", "location", "AI location access", "Ask before using location or allow without asking", "nearby near me gps permission privacy consent places weather forecast"),
        SettingSearchEntry("maps", "maps", "maps", "Default maps app", "Remember the app used to open AI place results", "map navigation google comaps vela osm chooser places directions"),
        SettingSearchEntry("places", "maps", "places", "Places in AI chat", "Find nearby places and show a map in your conversation", "nearest closest dunkin donuts gps lookup location physical places"),
        SettingSearchEntry("listen", "assistant", "phone", "Listen when opened", "Start on-device dictation when the assistant opens", "microphone speech voice input recognition speak listening offline"),
        SettingSearchEntry("rambler", "developerexperimental", "rambler", "Rambler mode", "Optional local request preparation; off by default and may add delay", "rambler ramble request prompt cleanup preparation distillation distill long messages model handoffs fast local experimental developer"),
        SettingSearchEntry("wakeword", "developerexperimental", "wakeword", "Hey Ripple", "Experimental on-device wake listening while the app is open or closed", "wake word microphone keyword offline speech foreground background listen default assistant experimental notification developer"),
        SettingSearchEntry("voice", "assistant", "phone", "Assistant voice", "Choose an installed voice, speed and pitch", "text to speech tts read aloud spoken replies speaking rate sound offline preview language"),
        SettingSearchEntry("assistant_search", "assistant", "phone", "Assistant search service", "Choose where explicit search requests go", "search requests use google lumo ask brave local ai lookup destination"),
        SettingSearchEntry("connections", "assistant", "providers", "AI connections", "Add and manage local and online assistants", "chatgpt gemini claude lumo grok xai x ai api key endpoint url provider chatbot custom bot"),
        SettingSearchEntry("imagegeneration", "tools", "imagegeneration", "Online image generation", "Choose an added image API connection and exact image model", "generate create image photo picture model provider openai gemini grok lumo assistant chat"),
        SettingSearchEntry("privacy", "assistant", "privacy", "Online photo sharing", "Erase metadata or send a Local AI description; choose a default or ask every time", "privacy mode private sensitive photos documents online local ai helper exif gps metadata default sharing description consent ask every time"),
        SettingSearchEntry("help", "assistant", "help", "Multi model mode", "Local and online assistants can help each other", "assistant help delegation online local subagent helper cooperation multimodel multi-model status"),
        SettingSearchEntry("askonline", "assistant", "help", "Ask before online help", "Approve online help for a conversation or always allow it", "permission consent automatic online assistant help approval ask first always allow wifi cellular"),
        SettingSearchEntry("onlinesources", "search", "sources", "Web sources in assistant chat", "Rank enabled sources; the first is preferred, followed by fallbacks", "web search engines live facts source settings private server phone local ai online sources rank ranking order move up down preferred brave ask brave duckduckgo google"),
        SettingSearchEntry("bravewebsite", "processing", "processing", "Brave text and translation default", "Choose Brave in the shared defaults after online approval", "ask brave ai website passthrough translate translation no api key text"),
        SettingSearchEntry("braveaisources", "search", "sources", "Include Brave AI sources", "Use Brave AI website answers for approved Local AI research", "ask brave ai research website online sources ranked preferred search"),
        SettingSearchEntry("googlesources", "search", "sources", "Include Google sources", "Include Google text search in approved current-information requests", "live current web facts sources google online helper text search"),
        SettingSearchEntry("bravesources", "search", "sources", "Include Brave sources", "Use Brave text search after online approval", "live current web facts sources brave private privacy online helper text search"),
        SettingSearchEntry("duckduckgosources", "search", "sources", "Include DuckDuckGo sources", "Use DuckDuckGo text search after online approval", "live current web facts sources duck duck go duckduckgo private privacy online helper text search"),
        SettingSearchEntry("models", "assistant", "models", "Local AI models", "Standard Fast, Balanced and Quality; optional High Quality and Max Quality", "download standard all install packs size performance lfm qwen offline model speed optional larger high max quality 3b 4b memory ram"),
        SettingSearchEntry("localcompute", "assistant", "models", "Local compute", "Choose Rust CPU, Automatic, Vulkan or an experimental compatible Qualcomm NPU model", "gpu npu qualcomm hexagon hardware acceleration rust vulkan automatic cpu performance inference backend"),
        SettingSearchEntry("kill", "assistant", "models", "Stop Local AI", "Stop local work and release its loaded model", "kill unload memory ram background performance lag battery"),
        SettingSearchEntry("fusion", "assistant", "models", "Fusion", "Choose among installed local models only; any two or more chat-and-photo packs", "auto fast balanced quality high max performance local ai download standard all"),
        SettingSearchEntry("localonly", "chatbehavior", "localmode", "Local only", "Prepare online requests and send them manually", "offline online internet ai toggle automatic upload"),
        SettingSearchEntry("conversionfallback", "tools", "conversionfallback", "Online conversion fallback", "Offer server conversion when local conversion cannot finish; asks before each file upload", "vert vertd video audio document media convert conversion fallback server upload consent permission local only assistant chat"),
        SettingSearchEntry("import", "assistant", "imports", "Imported local models", "Manage your own model files", "gguf projector import custom file mmproj"),
        SettingSearchEntry("memory", "memory", "memory", "Shared AI memory", "Review memory, learning and sharing preferences", "remember facts edit delete unified online offline local history retention days"),
        SettingSearchEntry("workspaces", "storage", "workspaces", "Workspaces", "Optional separate conversations and memory", "workspace project spaces separate chats memory work personal"),
        SettingSearchEntry("storageusage", "storage", "usage", "App storage usage", "A measured breakdown of models, chat history, snapshots and other files", "storage space usage size pie chart total breakdown disk app cache models snapshots history files"),
        SettingSearchEntry("optimizer", "memory", "optimizer", "Chat history optimizer", "Background maintenance preferences", "charging wifi idle shrink summarize compress storage"),
        SettingSearchEntry("history", "memory", "history", "Chat history retention", "Choose how long conversations are kept", "save days slider 30 90 forever infinite infinity delete memory"),
        SettingSearchEntry("localprompt", "prompts", "localprompt", "Local AI prompt", "Edit the screen-search instructions for Local AI", "pre prompt system instruction screen assist"),
        SettingSearchEntry("lumoprompt", "prompts", "lumoprompt", "Lumo prompt", "Edit the screen-search instructions for Lumo", "pre prompt system instruction screen assist online"),
        SettingSearchEntry("generalprompt", "prompts", "generalprompt", "General prompt", "Edit shared or per-assistant instructions for every task", "ai instructions pre prompt system common global all assistants"),
        SettingSearchEntry("chatprompt", "prompts", "chatprompt", "Main chat prompt", "Edit instructions for ordinary app conversations", "ai instructions pre prompt context chatting conversation"),
        SettingSearchEntry("voiceprompt", "prompts", "voiceprompt", "Voice assistant prompt", "Edit spoken conversation instructions", "ai instructions pre prompt context speech microphone audio speaking assistant"),
        SettingSearchEntry("visualprompt", "prompts", "visualprompt", "Screen visual search prompt", "Edit selected-image search instructions", "ai instructions pre prompt context visual image circled photo"),
        SettingSearchEntry("copyprompt", "prompts", "copyprompt", "Copy Text prompt", "Edit AI text-recognition assistance instructions", "ai instructions pre prompt context ocr selection original language"),
        SettingSearchEntry("translateprompt", "prompts", "translateprompt", "Translate prompt", "Edit AI screen-translation instructions", "ai instructions pre prompt context translation language"),
        SettingSearchEntry("bravetoolprompt", "prompts", "bravetoolprompt", "Brave AI tool prompt", "Edit guidance for proposing supported Ripple tools", "ask brave ai developer tool instructions json proposal local utilities prompt"),
        SettingSearchEntry("background", "lumo", "background", "Background AI analysis", "Choose a provider and analysis type for one frozen screen capture", "smart scan screenshot automatic local ai lumo ask brave custom provider model wifi cellular online"),
        SettingSearchEntry("preload", "lumo", "preload", "Prepare other search engines", "Optional background preparation of other results", "preload preloading local privacy direct background upload local ai google lumo brave ai speed"),
        SettingSearchEntry("languages", "languages", "packs", "Offline language packs", "Download, delete and redownload translation packs", "turkish chinese english all languages storage translation models"),
        SettingSearchEntry("ocr", "languages", "ocr", "OCR models and performance", "Auto, Balanced and Quality offline text recognition", "tesseract text copy non english turkish arabic recognition download traineddata custom models best mlkit auto adaptive balanced quality"),
        SettingSearchEntry("vibration", "haptics", "haptics", "Vibration and intensity", "Activation, toolbar and drawing controls", "haptics feedback strength vibrate percent 100 touch buzz"),
        SettingSearchEntry("snapshots", "storage", "storage", "Snapshot retention", "Choose how long saved screenshots are kept", "photos gallery days slider 30 90 forever infinity delete cleanup storage"),
        SettingSearchEntry("capturesaving", "storage", "storage", "Save screenshots", "Automatic saves accepted circle, Fullscreen or Translate actions; manual Save stays available", "automatic manual off capture saving snapshot saving screenshot save stop disable"),
        SettingSearchEntry("copytext_snapshot", "storage", "storage", "Save Copy Text screenshots", "Off by default; available when automatic screenshot saving is on", "copy text screenshot snapshot automatic save saving ocr copied"),
        SettingSearchEntry("snapshot_destination", "storage", "storage", "Screenshot save destination", "Choose Gallery, Snapshots or Both for saved captures", "capture photo image save destination gallery snapshots both"),
        SettingSearchEntry("translated_destination", "storage", "storage", "Translated screen save destination", "Choose where rendered translations are saved", "translation translated screen capture photo image save gallery snapshots both"),
        SettingSearchEntry("analysis", "storage", "storage", "Snapshot analysis", "OCR, translation and Local AI analysis preferences", "categorize categorize index automatic idle charging photo gallery"),
        SettingSearchEntry("folder", "storage", "storage", "Snapshot folder", "Storage location and saved-photo privacy", "hidden gallery photos directory file folder location"),
        SettingSearchEntry("about", "about", "about", "Ripple version", "Current Ripple beta build", "about build beta version plasticbuild"),
        SettingSearchEntry("appupdates", "about", "appupdates", "App updates", "Check, download and install Ripple updates from GitHub releases", "update updates upgrade new version download install apk github release check automatic"),
        SettingSearchEntry("updaterepository", "developercompatibility", "updaterepository", "App update repository", "Choose the public GitHub repository Ripple checks for updates", "update repository github owner name releases source developer"),
        SettingSearchEntry("patchnotes", "patchnotes", "patchnotes", "Patch notes", "Scroll through the archived changes in previous releases", "update changelog history previous release version added removed fixed build"),
        SettingSearchEntry("credits", "credits", "credits", "Credits and licenses", "Ripple, PlasticBuild and open-source contributors", "about ripple source license gpl contributors notices"),
        SettingSearchEntry("battery", "battery", "battery", "Battery and runtime", "Current process runtime and observed whole-device discharge", "developer diagnostics battery cpu foreground background measurement charge usage power session"),
        SettingSearchEntry("developer", "developer", "diagnostics", "Developer options", if (CoreTestFeatures.funModes) "AI diagnostics, experimental features, fun modes and compatibility" else "AI diagnostics, experimental features and compatibility", "advanced diagnostic development debug vibration"),
        SettingSearchEntry("capturetools", "developerexperimental", "capturetools", "Manual capture tool buttons", "Show extra capture buttons; off by default. Copy text still chooses tools automatically", "developer capture toolbar manual inspect text copy table formula latex arrange controls"),
        SettingSearchEntry("memorycleaner", "developerexperimental", "memorycleaner", "Memory cleaner experiments", "Manual idle Ripple release and selected-app system tools; off by default", "ram memory cleaner clean cleanup manual idle release selected apps app info force stop samsung device care optimizer developer experiment"),
        SettingSearchEntry("preparememory", "developerai", "preparememory", "Prepare RAM before Local AI loads", "Release an idle Ripple model before loading a different one", "ram memory clean cleanup reclaim resource local ai developer device care"),
        SettingSearchEntry("funmodes", "funmodes", "funmodes", "Fun modes", "Optional response styles; choose one or Off", "fun mode playful personality style response off jj optional tip developer"),
        SettingSearchEntry("localutilities", "tools", "localutilities", "Local utilities (preview)", "On-device text, list, number, date, color and image tools", "pinetools pine tools local offline utilities base64 hash random password statistics resize crop color developer"),
        SettingSearchEntry("faq", "about", "privacyinfo", "About and privacy", "How data, models and online services are used", "safe safety faq information help questions accessibility permissions"),
        SettingSearchEntry("donation", "about", "donation", "Support Ripple", "Donation link", "donate ko fi kofi plasticbuild support")
    ).filter { entry ->
        (CoreTestFeatures.documents || entry.id !in setOf("documenttools", "documentpack", "pdfocr", "conversionfallback")) &&
            (CoreTestFeatures.funModes || entry.id != "funmodes")
    }
    private val developerCategories = setOf("developer", "developerai", "developerexperimental",
        "developercompatibility", "funmodes", "haptics", "battery", "prompts")
    fun isDeveloperCategory(category: String): Boolean = category in developerCategories

    /** Preserve restored links and search anchors after regrouping controls. */
    fun destinationCategory(category: String, section: String?): String = when {
        category in setOf("developer", "about") && section == "backups" -> "backups"
        category == "search" && section == "bravewebsite" -> "processing"
        // Build 60: the document pack is installed from AI tools.
        category in setOf("developer", "developercompatibility") && section == "documentpack" -> "tools"
        category == "developer" && section in setOf("pdfocr", "localutilities", "taskplans") -> "tools"
        category == "assistant" && section in setOf("conversionfallback", "imagegeneration") -> "tools"
        category == "search" && section == "imagesearch" -> "tools"
        // Build 60: overlay effects are Appearance; Ghost preferences are Assistant & chat.
        category == "developereffects" -> "appearance"
        category == "developer" && section in setOf("ctsripple", "ctsripplespeed", "chattopfade") -> "overlayfx"
        category == "developerprivacy" -> "assistant"
        category == "developer" && section == "keepghost" -> "chatbehavior"
        // Build 60: Hey Ripple is an experimental Developer option.
        category == "assistant" && section == "wakeword" -> "developerexperimental"
        // Build 72: chat behavior and overlay/chat effects regrouped into their own submenus.
        category == "assistant" && section in setOf("localmode", "keepghost", "backgroundresponse", "thinkingdefault") -> "chatbehavior"
        category == "appearance" && section in setOf("ctsripple", "ctsripplespeed", "chattopfade", "chatautofollow") -> "overlayfx"
        category == "developer" && section in setOf("optionalmodels", "explicitmemory", "enhancedthinking", "showlocalmodel") -> "developerai"
        category == "developer" && section in setOf("editcompatibility", "patterns", "updaterepository") -> "developercompatibility"
        else -> category
    }

    private val categoryTerms = mapOf("tools" to "AI tools", "assistant" to "assistant chat", "activation" to "activation overlays",
        "processing" to "text translation", "search" to "search browser browsing", "memory" to "memory history",
        "lumo" to "screen assistance", "prompts" to "AI prompts instructions", "languages" to "text translation languages models", "haptics" to "touch feedback",
        "storage" to "memory history snapshots storage", "maps" to "assistant maps location", "about" to "about ripple", "backups" to "about backup restore export import", "preferences" to "preference setup", "appearance" to "appearance theme overlay effects",
        "chatbehavior" to "assistant chat behavior ghost local only background thinking", "overlayfx" to "appearance overlay effects circle search ripple chat fade",
        "developer" to "developer diagnostics AI prompts", "developerai" to "developer AI diagnostics", "developerexperimental" to "developer experimental preview",
        "developercompatibility" to "developer compatibility", "funmodes" to "developer fun modes response styles", "battery" to "developer battery runtime", "credits" to "about credits licenses", "patchnotes" to "about patch release notes")
    private data class Indexed(val entry: SettingSearchEntry, val title: String, val words: List<String>, val titleWords: Set<String>)
    private val marks = Regex("\\p{M}+")
    private val breaks = Regex("[^\\p{L}\\p{N}]+")
    private val ignored = setOf("how", "do", "i", "the", "a", "an", "to", "change", "setting", "settings")
    private fun normalize(value: String) = breaks.replace(marks.replace(Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD), ""), " ").trim()
    private val index = entries.map { entry ->
        val title = normalize(entry.title)
        Indexed(entry, title, normalize("${entry.title} ${entry.detail} ${entry.aliases} ${categoryTerms[entry.category].orEmpty()}").split(' ').distinct(), title.split(' ').toSet())
    }

    // Keep direct links/search wording useful after consolidating the former help panel.
    private val previousTitles = mapOf("help" to setOf("assistant help"))

    fun find(query: String, includeSetup: Boolean = true, includeImageGeneration: Boolean = false): List<SettingSearchEntry> {
        val normalized = normalize(query.take(160))
        if (normalized.isEmpty()) return emptyList()
        val tokens = normalized.split(' ').distinct().filter { it !in ignored }
        if (tokens.isEmpty()) return emptyList()
        return index.mapNotNull { item ->
            if (!includeSetup && item.entry.category == "preferences") return@mapNotNull null
            if (!includeImageGeneration && item.entry.id == "imagegeneration") return@mapNotNull null
            var total = if (normalized == item.title || normalized in previousTitles[item.entry.id].orEmpty()) 100 else if (item.title.contains(normalized)) 40 else 0
            for (token in tokens) {
                val score = item.words.maxOfOrNull { word -> when {
                    token == word -> if (word in item.titleWords) 16 else 10
                    word.startsWith(token) -> if (word in item.titleWords) 10 else 6
                    token.length >= 4 && oneEditApart(token, word) -> 2
                    else -> 0
                } } ?: 0
                if (score == 0) return@mapNotNull null
                total += score
            }
            item.entry to total
        }.sortedByDescending { it.second }.take(30).map { it.first }
    }

    /** Bounded spelling tolerance, including one adjacent transposition; no broad substring matches. */
    private fun oneEditApart(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0; var j = 0; var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++; continue }
            if (++edits > 1) return false
            if (a.length == b.length && i + 1 < a.length && a[i] == b[j + 1] && a[i + 1] == b[j]) { i += 2; j += 2 }
            else if (a.length > b.length) i++
            else if (b.length > a.length) j++
            else { i++; j++ }
        }
        return edits + (a.length - i) + (b.length - j) <= 1
    }
}
