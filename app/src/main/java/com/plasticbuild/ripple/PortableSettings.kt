package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import com.plasticbuild.ripple.data.OverlayConfigCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal object PortableSettings {
    private val workspaceKeys = setOf("lumo_history_days", "chat_history_saving", "chat_history_optimizer")
    private val types = (PortableSettingsKeys.types - setOf("complete", "eligible", "privacy_accepted", "image_generation_revision", "launcher_icon_choice")) + mapOf(
        CustomBrowserEngines.KEY to "String",
        "overlay_long_press_delay_ms" to "Int", "lumo_history_days" to "Int", "chat_history_saving" to "Boolean",
        "recently_deleted_days" to "Int", "chat_history_optimizer" to "Boolean", "snapshot_history_enabled" to "Boolean", "snapshot_retention_days" to "Int",
        "translated_screen_automatic_save" to "Boolean", "snapshot_save_destination" to "String", "translated_screen_save_destination" to "String")
    private fun fail(): Nothing = throw IOException("This settings backup contains invalid or unsupported values. Settings were not changed.")
    private fun encode(values: Map<String, *>, allowed: Set<String> = types.keys) = JSONObject().apply {
        values.forEach { (key, value) -> if (key in allowed) {
            val type = types[key] ?: return@forEach
            val encoded = when (value) { is Set<*> -> JSONArray(value.toList().sortedBy { it.toString() }); else -> value }
            val row = JSONObject().put("type", type).put("value", encoded)
            decodeValue(key, row) // Fail export too if on-device values are corrupt.
            put(key, row)
        } }
    }
    private fun decodeValue(key: String, row: JSONObject): Any {
        val type = types[key] ?: fail()
        if (row.getString("type") != type || row.isNull("value")) fail()
        val value = row.get("value")
        val decoded: Any = when (type) {
            "Boolean" -> value as? Boolean ?: fail()
            "Int" -> { if (value !is Number || value.toDouble() != value.toInt().toDouble()) fail(); value.toInt() }
            "Long" -> { if (value !is Number || value.toString().toLongOrNull() == null) fail(); value.toLong() }
            "Float" -> { if (value !is Number || !value.toFloat().isFinite()) fail(); value.toFloat() }
            "String" -> (value as? String)?.takeIf { it.length <= 65536 } ?: fail()
            "StringSet" -> {
                val array = value as? JSONArray ?: fail(); if (array.length() > 100) fail()
                (0 until array.length()).map { (array.get(it) as? String)?.takeIf { text -> text.length <= 256 } ?: fail() }.toSet()
            }
            else -> fail()
        }
        if (key == "recently_deleted_days" && (decoded !is Int || decoded !in com.plasticbuild.ripple.data.RecentlyDeletedSettings.OPTIONS)) fail()
        if (key in setOf("lumo_history_days", "snapshot_retention_days") && (decoded !is Int || !RetentionChoices.validDays(decoded))) fail()
        if (key == "overlay_long_press_delay_ms" && (decoded !is Int || decoded !in 200..2000)) fail()
        if (key == "cts_backdrop_blur_dp" && (decoded !is Int || decoded !in 0..32)) fail()
        if (key == SearchPreloadSettings.MODE_KEY && SearchPreloadMode.entries.none { it.key == decoded }) fail()
        if (key == ResearchSettings.KEY && ResearchMode.entries.none { it.name == decoded }) fail()
        if (key == ResearchSettings.FOCUS_KEY && ResearchFocus.entries.none { it.name == decoded }) fail()
        if (key == ResearchSettings.DATE_KEY && ResearchDateWindow.entries.none { it.name == decoded }) fail()
        if (key == ResearchSettings.DOMAINS_KEY && (decoded !is String || ResearchFilterPolicy.parseDomains(decoded) == null)) fail()
        if (key == CustomBrowserEngines.KEY && (decoded !is String || !CustomBrowserEngines.validBackup(decoded))) fail()
        return decoded
    }
    private fun decode(json: JSONObject, allowed: Set<String> = types.keys): Map<String, Any> {
        if (json.length() > types.size) fail()
        return json.keys().asSequence().associateWith { key ->
            if (key !in allowed) fail()
            decodeValue(key, json.getJSONObject(key))
        }
    }
    internal fun export(context: Context, data: File) {
        val rows = WorkspaceStore.backupRecords(context)
        val json = JSONObject().put("workspaces", RippleBackup.recordsJson(rows))
            .put("global", encode(context.getSharedPreferences("circle_custom", 0).all +
                (SearchPreloadSettings.MODE_KEY to SearchPreloadSettings.mode(context).key)))
        val workspaces = JSONObject()
        rows.filter { it.id != WorkspaceId.DEFAULT }.forEach { row ->
            workspaces.put(row.id.value, encode(WorkspaceStore.preferences(WorkspaceStore.bound(context, row.id)).all, workspaceKeys))
        }
        json.put("workspaceSettings", workspaces)
        val overlay = context.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null)
        if (overlay != null) json.put("overlay", JSONObject(OverlayConfigCodec.encode(OverlayConfigCodec.decode(overlay))))
        File(data, "metadata").mkdirs()
        File(data, "metadata/settings.json").writeText(json.toString())
    }
    internal fun restore(context: Context, data: File) {
        val files = data.walkTopDown().filter { it.isFile }.toList()
        if (files.size != 1 || files.single().relativeTo(data).invariantSeparatorsPath != "metadata/settings.json" || files.single().length() > 4L * 1024 * 1024) fail()
        val json = JSONObject(files.single().readText())
        val rows = RippleBackup.records(json)
        val global = decode(json.getJSONObject("global")).mapValues { (key, value) ->
            if (key == CustomBrowserEngines.KEY) CustomBrowserEngines.restoredBackup(value as String) else value
        }.toMutableMap().apply {
            // Old backups did not store a mode; restoring one cannot inherit Direct from this phone.
            if ("prepare_other_search_engines" in this && SearchPreloadSettings.MODE_KEY !in this)
                put(SearchPreloadSettings.MODE_KEY, SearchPreloadMode.LOCAL.key)
        }
        val workspace = json.getJSONObject("workspaceSettings")
        val changes = mutableListOf<Pair<SharedPreferences, Map<String, Any>>>()
        changes += context.getSharedPreferences("circle_custom", 0) to global
        val workspaceChanges = workspace.keys().asSequence().associateWith { id ->
            if (id == "default" || rows.none { it.id.value == id }) fail()
            decode(workspace.getJSONObject(id), workspaceKeys)
        }
        val overlay = if (json.has("overlay")) {
            val raw = json.getJSONObject("overlay").toString()
            // Store only decoded/normalized public overlay configuration, with editor state retired.
            OverlayConfigCodec.encode(OverlayConfigCodec.decode(raw).copy(activeSegmentIndex = -1))
        } else null
        WorkspaceStore.restoreBackupRecords(context, rows, dryRun = true)
        WorkspaceStore.restoreBackupRecords(context, rows)
        workspaceChanges.forEach { (id, values) -> changes += WorkspaceStore.preferences(WorkspaceStore.bound(context, WorkspaceId(id))) to values }
        if (overlay != null) changes += context.getSharedPreferences("overlay_prefs", 0) to mapOf("overlay_config" to overlay)
        val previous = changes.map { (prefs, values) -> prefs to values.keys.associateWith { prefs.all[it] } }
        try { changes.forEach { (prefs, values) -> if (!write(prefs, values)) throw IOException("Could not commit restored settings.") } }
        catch (failure: Exception) {
            val rolledBack = previous.map { (prefs, values) -> write(prefs, values) }.all { it }
            throw IOException(if (rolledBack) "Settings could not be saved; previous values were restored." else "Settings storage failed. Some values may have changed. Check storage and retry.", failure)
        }
        CustomBrowserEngines.initialize(context)
        SearchPreloadSettings.settingsRestored()
    }
    private fun write(prefs: SharedPreferences, values: Map<String, Any?>): Boolean {
        val edit = prefs.edit()
        values.forEach { (key, value) -> when (value) {
            null -> edit.remove(key)
            is Boolean -> edit.putBoolean(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is String -> edit.putString(key, value)
            is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(key, value as Set<String>) }
            else -> fail()
        } }
        return edit.commit()
    }
}
