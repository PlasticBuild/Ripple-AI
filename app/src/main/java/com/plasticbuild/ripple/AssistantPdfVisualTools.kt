package com.plasticbuild.ripple

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/** Bundled visual pages are commands only when selected by the current user's instruction. */
internal object AssistantPdfVisualTools {
    const val CATALOG_MARKER = "Document tool picker"
    data class Entry(val id: String, val name: String, val unavailableReason: String? = null)
    data class CatalogEntry(val id: String, val name: String, val interactive: Boolean, val unavailableReason: String? = null)
    data class Selection internal constructor(val route: String, val title: String) {
        init {
            require(route != "timestamp-pdf" && route.length <= 64 && Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(route))
            require(title.length in 1..96 && title.none(Char::isISOControl))
        }
        val allowsEmptyInputs: Boolean get() = route in blankTools
        fun plan() = AssistantPdfPlan(listOf(AssistantPdfPlan.Step(route, JSONObject())))
    }
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val text: String) : Decision
        data class Open(val selection: Selection) : Decision
    }
    private val blankTools = setOf("form-creator", "pdf-workflow")
    private const val TIMESTAMP_REASON = "Trusted PDF timestamps need an external timestamp authority. Ripple's offline document tools cannot perform that operation. No file was uploaded or changed."
    data class Invocation(val id: String, val options: String)
    private val open = Regex("^(?:please\\s+)?(?:open|use)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private fun normalized(value: String) = value.trim().lowercase(Locale.ROOT).replace(Regex("[\\s_-]+"), " ")

    fun catalog(context: Context): List<Entry> = if (!CoreTestFeatures.documents) emptyList() else runCatching {
        context.assets.open(AssistantPdfTools.MANIFEST_ASSET).bufferedReader().use { catalog(JSONObject(it.readText())) }
    }.getOrDefault(emptyList())

    fun allTools(context: Context): List<CatalogEntry> = if (!CoreTestFeatures.documents) emptyList() else runCatching {
        context.assets.open(AssistantPdfTools.MANIFEST_ASSET).bufferedReader().use { reader ->
            val manifest = JSONObject(reader.readText())
            val visual = catalog(manifest).map { CatalogEntry(it.id, it.name, true, it.unavailableReason) }
            val tools = manifest.getJSONArray("tools")
            val automatic = (0 until tools.length()).map { index -> tools.getJSONObject(index).let {
                CatalogEntry(it.getString("id"), it.getString("name"), false)
            } }
            (automatic + visual).also { entries -> require(entries.map { it.id }.distinct().size == entries.size) }
        }
    }.getOrDefault(emptyList())

    internal fun catalog(manifest: JSONObject): List<Entry> {
        require(manifest.optInt("version") == 1)
        val array = manifest.getJSONArray("interactive")
        require(array.length() in 1..64)
        val entries = (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            val id = row.getString("id"); val name = row.getString("name")
            require(id.length <= 64 && Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(id))
            require(name.length in 1..96 && name.none(Char::isISOControl))
            Entry(id, name, TIMESTAMP_REASON.takeIf { id == "timestamp-pdf" })
        }
        require(entries.map { it.id }.distinct().size == entries.size)
        require(entries.map { normalized(it.name) }.distinct().size == entries.size)
        return entries
    }

    fun requested(context: Context, text: String): Boolean {
        if (!CoreTestFeatures.documents) return false
        return runCatching { context.assets.open(AssistantPdfTools.MANIFEST_ASSET).bufferedReader().use {
            invocation(JSONObject(it.readText()), text) != null
        } }.getOrDefault(false)
    }

    internal fun openRequest(manifest: JSONObject, text: String, sources: List<LumoAttachment>): Decision {
        val invocation = invocation(manifest, text) ?: return Decision.None
        val entry = catalog(manifest).firstOrNull { invocation.id == it.id }
            ?: return Decision.None
        if (invocation.options.isNotEmpty()) return Decision.Clarify("Open this visual tool on its own, then choose its options inside the chat panel.")
        return select(entry, sources)
    }

    internal fun select(entry: Entry, sources: List<LumoAttachment>): Decision {
        entry.unavailableReason?.let { return Decision.Clarify(it) }
        if (sources.size > 6 || sources.sumOf { it.bytes.toLong() } > 24L * 1024 * 1024)
            return Decision.Clarify("Choose up to six files totaling no more than 24 MB for the inline document tool.")
        if (sources.isEmpty() && entry.id !in blankTools)
            return Decision.Clarify("Attach the original files for ${entry.name}, then send Open ${entry.name}. The tool will open inside this chat.")
        if (entry.id == "psd-to-pdf") {
            if (sources.any { it.document == null || !it.name.endsWith(".psd", true) })
                return Decision.Clarify("Attach Photoshop PSD files for ${entry.name}.")
        } else if (entry.id !in blankTools && sources.none { it.pdf != null }) {
            return Decision.Clarify("Attach a PDF for ${entry.name}. Other attached files can be selected for supporting inputs in the tool.")
        }
        if (entry.id in setOf("compare-pdfs", "duplex-collate") && sources.count { it.pdf != null } < 2)
            return Decision.Clarify("Attach at least two PDFs for ${entry.name}.")
        return Decision.Open(Selection(entry.id, entry.name))
    }

    internal fun invocation(manifest: JSONObject, text: String): Invocation? {
        if (text.length !in 1..2000 || text.any { it.isISOControl() } || text.trim().firstOrNull() in setOf('"', '\'')) return null
        val raw = open.matchEntire(text.trim().trimEnd('.', '!'))?.groupValues?.get(1) ?: return null
        val entries = listOf("tools", "interactive").flatMap { key ->
            val array = manifest.getJSONArray(key)
            (0 until array.length()).map { array.getJSONObject(it) }
        }
        // Exact app-owned manifest names/IDs, with an optional explicit option suffix.
        // Longest names win; payload text and operation aliases cannot select another tool.
        val names = entries.flatMap { row -> listOf(row.getString("id"), row.getString("name")).map { it to row.getString("id") } }
            .sortedByDescending { it.first.length }
        for ((name, id) in names) {
            if (raw.equals(name, true)) return Invocation(id, "")
            if (raw.length > name.length && raw.startsWith(name, true) && raw[name.length].isWhitespace())
                return Invocation(id, raw.substring(name.length).trim())
        }
        return null
    }
}
