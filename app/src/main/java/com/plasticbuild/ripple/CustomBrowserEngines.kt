package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class CustomBrowserEngine(val id: String, val title: String, val urlTemplate: String,
    val enabled: Boolean, val revision: String)

internal object CustomBrowserMediaPolicy {
    fun permitsImage(engineId: String, mode: OnlineMediaMode) = !CustomBrowserEngines.isId(engineId) ||
        (CustomBrowserEngines.enabled(engineId) && mode == OnlineMediaMode.ERASE_METADATA)
    fun ownsRequest(engineId: String, configuration: String?, mode: OnlineMediaMode) =
        permitsImage(engineId, mode) && (!CustomBrowserEngines.isId(engineId) ||
            configuration != null && configuration == CustomBrowserEngines.configuration(engineId))
}

/** Private local website registry, separate from API connections; never part of public defaults. */
object CustomBrowserEngines {
    const val KEY = "custom_browser_engines_v1"
    const val MAX_ENGINES = 12
    private val current = MutableStateFlow<List<CustomBrowserEngine>>(emptyList())
    val records = current.asStateFlow()
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    @JvmStatic fun isId(id: String) = id.matches(Regex("browser_[a-f0-9]{32}"))
    @JvmStatic fun find(id: String): CustomBrowserEngine? = current.value.firstOrNull { it.id == id }
    @JvmStatic fun ids(): List<String> = current.value.map { it.id }
    @JvmStatic fun enabled(id: String) = find(id)?.enabled == true
    @JvmStatic fun label(id: String) = find(id)?.title ?: "Unavailable website"
    @JvmStatic fun configuration(id: String): String? = find(id)?.takeIf { it.enabled }?.revision
    @JvmStatic fun searchUrl(id: String, text: String): String? = find(id)?.takeIf { it.enabled }
        ?.let { CustomBrowserUrlPolicy.searchUrl(it.urlTemplate, text) }
    @JvmStatic fun landingUrl(id: String): String? = searchUrl(id, "")
    @JvmStatic fun allowedOrigin(id: String, pageUrl: String?): Boolean = find(id)?.takeIf { it.enabled }
        ?.let { CustomBrowserUrlPolicy.allowedImagePage(it.urlTemplate, pageUrl) } == true

    /** Read on route entry as well as Settings entry, so process restart never loses custom routes. */
    @JvmStatic @Synchronized fun initialize(context: Context) {
        current.value = decode(prefs(context).all[KEY] as? String)
    }

    internal fun decode(value: String?): List<CustomBrowserEngine> = try {
        if (value == null || value.length > 32768) emptyList() else {
            val array = JSONArray(value)
            if (array.length() > MAX_ENGINES) emptyList() else (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id"); val title = item.optString("title")
                val template = item.optString("url"); val revision = item.optString("revision")
                if (!isId(id) || !revision.matches(Regex("[a-f0-9]{32}")) ||
                    CustomBrowserUrlPolicy.nameError(title) != null || CustomBrowserUrlPolicy.urlError(template) != null) null
                else CustomBrowserEngine(id, title.trim(), template.trim(), item.optBoolean("enabled", false), revision)
            }.distinctBy { it.id }
        }
    } catch (_: Exception) { emptyList() }

    private fun encode(records: List<CustomBrowserEngine>): String =
        JSONArray().also { array -> records.forEach { record -> array.put(JSONObject()
            .put("id", record.id).put("title", record.title).put("url", record.urlTemplate)
            .put("enabled", record.enabled).put("revision", record.revision)) } }.toString()

    internal fun validBackup(value: String): Boolean = try {
        if (value.length > 32768) false else {
            val array = JSONArray(value)
            val decoded = decode(value)
            decoded.size == array.length() && (0 until array.length()).all { index ->
                val row = array.getJSONObject(index)
                row.keys().asSequence().toSet() == setOf("id", "title", "url", "enabled", "revision") &&
                    row.get("enabled") is Boolean && listOf("id", "title", "url", "revision").all { row.get(it) is String }
            }
        }
    } catch (_: Exception) { false }

    /** Restoring settings cannot revive a pre-restore image capability with the same saved nonce. */
    internal fun restoredBackup(value: String): String {
        require(validBackup(value)) { "Invalid custom search website settings." }
        return encode(decode(value).map { it.copy(revision = nonce()) })
    }

    private fun write(context: Context, records: List<CustomBrowserEngine>) {
        val value = encode(records)
        require(value.length <= 32768) { "The saved website list is too large." }
        prefs(context).edit().putString(KEY, value).apply()
        current.value = records
    }
    private fun nonce() = UUID.randomUUID().toString().replace("-", "")

    @JvmStatic @Synchronized fun save(context: Context, id: String?, title: String, template: String): CustomBrowserEngine {
        initialize(context)
        require(CustomBrowserUrlPolicy.nameError(title) == null) { CustomBrowserUrlPolicy.nameError(title).orEmpty() }
        require(CustomBrowserUrlPolicy.urlError(template) == null) { CustomBrowserUrlPolicy.urlError(template).orEmpty() }
        val clean = title.trim()
        require(EngineSupport.NAMES.none { it.equals(clean, ignoreCase = true) } &&
            !clean.equals("Google AI", ignoreCase = true) && current.value.none { it.id != id && it.title.equals(clean, ignoreCase = true) })
            { "Choose a name different from the other search destinations." }
        val previous = id?.let { key -> find(key) ?: throw IllegalArgumentException("This website was removed. Add it again.") }
        require(previous != null || current.value.size < MAX_ENGINES) { "You can add up to $MAX_ENGINES websites." }
        val record = CustomBrowserEngine(previous?.id ?: "browser_${nonce()}", clean, template.trim(), previous?.enabled ?: true, nonce())
        write(context, if (previous == null) current.value + record else current.value.map { if (it.id == id) record else it })
        return record
    }

    @JvmStatic @Synchronized fun setEnabled(context: Context, id: String, value: Boolean): Boolean {
        initialize(context)
        val record = find(id) ?: return false
        if (record.enabled != value) write(context, current.value.map { if (it.id == id) it.copy(enabled = value, revision = nonce()) else it })
        return true
    }

    @JvmStatic @Synchronized fun delete(context: Context, id: String) {
        initialize(context)
        write(context, current.value.filterNot { it.id == id })
        val order = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
        order.edit().putString("search_engine_order", order.getString("search_engine_order", "").orEmpty()
            .split(',').filterNot { it == id }.joinToString(",")).apply()
    }
}
