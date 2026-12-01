package com.plasticbuild.ripple

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

/** An explicit preference boundary, never a dump of SharedPreferences or workspace records. */
internal object ReusableSettingsProfile {
    const val CAPTURE_SCOPE = "ripple-reusable-settings-capture"
    const val PUBLIC_SCOPE = "ripple-public-release-defaults"
    const val MAX_BYTES = 4 * 1024 * 1024
    data class Address(val store: String, val key: String)
    data class Spec(val address: Address, val type: String,
        val effective: (suspend (Context) -> Any?)? = null,
        val valid: (Any) -> Boolean = { true }, val optional: Boolean = false,
        val normalize: (Any) -> Any = { it }, val preferEffective: Boolean = false,
        val privateValue: (Any) -> Boolean = { false })
    data class Value(val spec: Spec, val value: Any)

    private fun fields(json: JSONObject) = json.keys().asSequence().toSet()
    private fun fail(): Nothing = throw IllegalArgumentException("Invalid reusable settings profile.")

    internal fun decodeValue(spec: Spec, row: JSONObject): Any {
        if (fields(row) != setOf("store", "key", "type", "value") ||
            row.getString("store") != spec.address.store || row.getString("key") != spec.address.key ||
            row.getString("type") != spec.type || row.isNull("value")) fail()
        val raw = row.get("value")
        val value: Any = when (spec.type) {
            "Boolean" -> raw as? Boolean ?: fail()
            "Int" -> (raw as? Number)?.let { if (it.toDouble() != it.toInt().toDouble()) fail(); it.toInt() } ?: fail()
            "Long" -> (raw as? Number)?.toString()?.toLongOrNull() ?: fail()
            "Float" -> (raw as? Number)?.toFloat()?.takeIf(Float::isFinite) ?: fail()
            "String" -> (raw as? String)?.takeIf { it.length <= 65_536 } ?: fail()
            "StringSet" -> {
                val list = raw as? JSONArray ?: fail()
                if (list.length() > 100) fail()
                val values = (0 until list.length()).map {
                    (list.get(it) as? String)?.takeIf { text -> text.length <= 256 } ?: fail()
                }
                if (values.toSet().size != values.size) fail()
                values.toSet()
            }
            else -> fail()
        }
        if (!spec.valid(value)) fail()
        return value
    }

    internal fun row(spec: Spec, value: Any): JSONObject = JSONObject()
        .put("store", spec.address.store).put("key", spec.address.key).put("type", spec.type)
        .put("value", if (value is Set<*>) JSONArray(value.map { it as String }.sorted()) else value)
        .also { decodeValue(spec, it) }

    internal fun decodePublic(json: JSONObject, specs: List<Spec>): Pair<String, List<Value>> {
        if (fields(json) != setOf("schema", "scope", "revision", "rootReviewed", "rows") ||
            json.get("schema") != 1 || json.getString("scope") != PUBLIC_SCOPE ||
            json.get("rootReviewed") != true) fail()
        val revision = json.getString("revision")
        if (!revision.matches(Regex("[A-Za-z0-9._-]{1,80}"))) fail()
        val known = specs.associateBy { it.address }
        if (known.size != specs.size) fail()
        val rows = json.getJSONArray("rows")
        if (rows.length() > 1024) fail()
        val seen = HashSet<Address>()
        val values = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val address = Address(row.getString("store"), row.getString("key"))
            if (!seen.add(address)) fail()
            val spec = known[address] ?: fail()
            val value = decodeValue(spec, row)
            if (spec.privateValue(value)) fail()
            Value(spec, value)
        }
        return revision to values
    }

    internal suspend fun capture(context: Context, specs: List<Spec> = ReusableSettingsRegistry.specs): JSONObject {
        val base = WorkspaceStore.base(context)
        // Public defaults describe global/default-workspace policy, never a named
        // workspace's identity or private contents. This also avoids selecting a
        // workspace merely to export reusable settings.
        val effectiveContext = WorkspaceStore.bound(base, WorkspaceId.DEFAULT)
        val snapshots = specs.map { it.address.store }.distinct()
            .associateWith { base.getSharedPreferences(it, 0).all.toMap() }
        val rows = JSONArray()
        val unresolved = JSONArray()
        val inherited = JSONArray()
        val privateChoices = JSONArray()
        for (spec in specs) {
            coroutineContext.ensureActive()
            val stored = snapshots.getValue(spec.address.store)
            val value = if (spec.preferEffective) spec.effective?.invoke(effectiveContext)
                else if (stored.containsKey(spec.address.key)) stored[spec.address.key]
                else spec.effective?.invoke(effectiveContext)
            if (value != null && spec.privateValue(value)) {
                privateChoices.put(JSONObject().put("store", spec.address.store).put("key", spec.address.key))
            } else if (value != null) rows.put(row(spec, spec.normalize(value)))
            else if (!spec.optional) unresolved.put(JSONObject().put("store", spec.address.store).put("key", spec.address.key))
            else inherited.put(JSONObject().put("store", spec.address.store).put("key", spec.address.key))
        }
        return JSONObject().put("schema", 1).put("scope", CAPTURE_SCOPE)
            .put("build", JSONObject().put("versionCode", BuildConfig.VERSION_CODE).put("versionName", BuildConfig.VERSION_NAME))
            .put("requiresRootReview", true).put("rows", rows)
            .put("coverage", JSONObject().put("registeredSettings", specs.size).put("exportedSettings", rows.length())
                .put("policyScope", "global-and-default-workspace")
                .put("unresolvedEffectiveDefaults", unresolved).put("effectiveDefaultsComplete", unresolved.length() == 0)
                .put("inheritedAbsentChoices", inherited).put("privateChoicesOmitted", privateChoices)
                .put("excludedPrivateStateOmitted", true).put("customTextRequiresReview", true)
                .put("intentionalExclusions", JSONArray(ReusableSettingsRegistry.intentionalExclusions)))
    }

    suspend fun export(context: Context, destination: Uri): String = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val result = capture(context)
        val bytes = result.toString(2).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "Reusable settings profile is too large." }
        coroutineContext.ensureActive()
        context.contentResolver.openOutputStream(destination, "wt")?.use { stream -> stream.write(bytes) }
            ?: throw IllegalStateException("Could not open the settings destination.")
        val count = result.getJSONArray("rows").length()
        val missing = result.getJSONObject("coverage").getJSONArray("unresolvedEffectiveDefaults").length()
        if (missing == 0) "Exported $count reusable settings. Review the profile before publishing."
        else "Exported $count reusable settings; $missing effective defaults need review. This is not a complete profile."
    }
}
