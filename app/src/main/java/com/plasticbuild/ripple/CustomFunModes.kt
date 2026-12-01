package com.plasticbuild.ripple

import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class CustomFunMode(val id: String, val name: String, val instructions: String)

/** Immutable selection captured when a user message is accepted. */
internal data class FunModeSelection(val id: String, val mode: FunMode, val instructions: String = "") {
    companion object {
        fun builtin(mode: FunMode): FunModeSelection = if (mode == FunMode.CUSTOM) builtin(FunMode.OFF)
            else FunModeSelection(mode.id, mode)
    }
}

internal data class CustomFunModeWriteResult(val mode: CustomFunMode? = null, val error: String? = null)

/** Recovered Build 61 storage bounds; malformed saved values never become prompt instructions. */
internal object CustomFunModes {
    const val KEY = "dev_custom_fun_modes_v1"
    const val MAX_MODES = 12
    const val MAX_NAME = 48
    const val MAX_INSTRUCTIONS = 2000
    const val MAX_JSON = 160_000

    fun validationError(name: String, instructions: String): String? = when {
        name.isBlank() -> "Enter a mode name."
        name.length > MAX_NAME -> "Names can have up to 48 characters."
        name.any(Character::isISOControl) -> "Use a single line for the name."
        instructions.isBlank() -> "Enter reply instructions."
        !validInstructions(instructions) -> "Instructions can have up to 2000 characters of text."
        else -> null
    }

    fun validInstructions(value: String): Boolean = value.isNotBlank() && value.length <= MAX_INSTRUCTIONS &&
        value.none { Character.isISOControl(it) && it !in "\n\r\t" }

    fun builtinName(value: String): Boolean = FunMode.entries.any {
        it != FunMode.CUSTOM && it.title.equals(value, ignoreCase = true)
    }

    fun validId(value: String): Boolean = runCatching {
        value == "custom:" + UUID.fromString(value.removePrefix("custom:"))
    }.getOrDefault(false)

    fun decode(value: String?): List<CustomFunMode> {
        if (value == null || value.length > MAX_JSON) return emptyList()
        return try {
            val array = JSONArray(value)
            if (array.length() > MAX_MODES) return emptyList()
            val ids = HashSet<String>()
            val names = HashSet<String>()
            buildList {
                for (index in 0 until array.length()) {
                    val row = array.optJSONObject(index) ?: continue
                    val id = row.opt("id") as? String ?: continue
                    val name = row.opt("name") as? String ?: continue
                    val instructions = row.opt("instructions") as? String ?: continue
                    val folded = name.lowercase(Locale.ROOT)
                    if (!validId(id) || validationError(name, instructions) != null || builtinName(name) ||
                        id in ids || folded in names) continue
                    ids += id; names += folded
                    add(CustomFunMode(id, name, instructions))
                }
            }
        } catch (_: org.json.JSONException) { emptyList() }
    }

    fun encode(modes: List<CustomFunMode>): String = JSONArray().apply {
        modes.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("instructions", it.instructions)) }
    }.toString()
}
