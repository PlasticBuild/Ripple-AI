package com.plasticbuild.ripple

internal data class SettingControlTarget(val category: String, val section: String)
internal data class SettingControlGroup(val target: SettingControlTarget, val matches: List<SettingSearchEntry>)

/** Pure search metadata. Related leaves share their existing control group once;
 * no views, preferences, models, histories or online services are touched here.
 */
internal object SettingsInlineResults {
    // These are category/setup navigation, rather than settings controls.
    val navigationOnlyIds = setOf("setup", "developer")
    private val sections = mapOf(
        "activation" to setOf("overlays"),
        "processing" to setOf("processing", "bravewebsite"),
        "search" to setOf("engines", "browser", "browserprivacy", "sources"),
        "languages" to setOf("packs", "ocr"),
        "haptics" to setOf("haptics"),
        "appearance" to setOf("theme", "blur", "animations", "navigation"),
        "overlayfx" to setOf("ctsripple", "ctsripplespeed", "chattopfade", "chatautofollow"),
        "assistant" to setOf("phone", "providers", "privacy", "help", "models", "imports"),
        "chatbehavior" to setOf("localmode", "keepghost", "backgroundresponse", "thinkingdefault"),
        "tools" to setOf("overview", "documentpack", "pdfocr", "conversionfallback", "localutilities", "scenarios", "taskplans", "imagesearch", "imagegeneration"),
        "maps" to setOf("places", "location", "maps"),
        "memory" to setOf("memory", "optimizer", "history"),
        "prompts" to setOf("generalprompt", "chatprompt", "voiceprompt", "visualprompt", "copyprompt", "translateprompt", "bravetoolprompt"),
        "lumo" to setOf("background", "preload"),
        "storage" to setOf("usage", "workspaces", "storage"),
        "reliability" to setOf("status"),
        "backups" to setOf("backups"),
        "developerai" to setOf("optionalmodels", "explicitmemory", "enhancedthinking", "localstreaming", "localreplylimit", "preparememory", "vulkancompute", "npucompute", "localbenchmark", "showlocalmodel", "debugmode"),
        "developerexperimental" to setOf("capturetools", "memorycleaner", "wakeword", "rambler"),
        "developercompatibility" to setOf("updaterepository", "editcompatibility", "patterns"),
        "funmodes" to setOf("funmodes"),
        "battery" to setOf("battery"),
        "patchnotes" to setOf("patchnotes"),
        "credits" to setOf("credits"),
        "about" to setOf("about", "appupdates", "privacyinfo", "donation"),
    )

    fun target(entry: SettingSearchEntry): SettingControlTarget? {
        if (entry.id in navigationOnlyIds) return null
        val category = SettingsSearch.destinationCategory(entry.category, entry.section)
        val section = when {
            category == "prompts" && entry.section in setOf("localprompt", "lumoprompt") -> "visualprompt"
            category == "appearance" && entry.section == "motion" -> "animations"
            else -> entry.section
        }
        require(section in sections[category].orEmpty()) {
            "No inline control group for settings entry ${entry.id}"
        }
        return SettingControlTarget(category, section)
    }

    /** Linked grouping preserves the strongest matching leaf's position and all
     * matching IDs without rendering a shared controls panel more than once.
     */
    fun groups(matches: List<SettingSearchEntry>): List<SettingControlGroup> {
        val groups = linkedMapOf<SettingControlTarget, MutableList<SettingSearchEntry>>()
        matches.forEach { entry -> target(entry)?.let { target ->
            val leaves = groups.getOrPut(target) { mutableListOf() }
            if (leaves.none { it.id == entry.id }) leaves += entry
        } }
        return groups.map { (target, leaves) -> SettingControlGroup(target, leaves.toList()) }
    }
}
