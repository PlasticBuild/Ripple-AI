package com.plasticbuild.ripple

import android.content.Context

/** Only the global Dev selection is saved. Conversation counters/timers are RAM-only. */
internal object FunModePreferences {
    const val KEY = "dev_fun_mode_v1"
    const val JJ_VENMO_KEY = "dev_jj_tip_venmo"

    fun jjVenmo(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(JJ_VENMO_KEY, false)
    } catch (_: ClassCastException) { false }

    fun saveJjVenmo(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(JJ_VENMO_KEY, enabled).apply()
    }

    fun selection(context: Context): FunMode = capture(context).mode

    fun capture(context: Context): FunModeSelection {
        if (!CoreTestFeatures.funModes) return FunModeSelection.builtin(FunMode.OFF)
        val value = try { context.getSharedPreferences("circle_custom", 0).getString(KEY, null) }
            catch (_: ClassCastException) { null }
        if (value?.startsWith("custom:") == true) customModes(context).firstOrNull { it.id == value }?.let {
            return FunModeSelection(it.id, FunMode.CUSTOM, it.instructions)
        }
        return FunModeSelection.builtin(FunMode.fromId(value))
    }

    fun save(context: Context, mode: FunMode) {
        save(context, FunModeSelection.builtin(mode).id)
    }

    fun save(context: Context, selectionId: String) {
        if (!CoreTestFeatures.funModes) return
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val accepted = if (customModes(context).any { it.id == selectionId }) selectionId
            else FunModeSelection.builtin(FunMode.fromId(selectionId)).id
        val stored = try { prefs.getString(KEY, null) } catch (_: ClassCastException) { null }
        // Explicit Apply can repair an invalid value; reading never migrates it.
        if (stored != accepted) prefs.edit().putString(KEY, accepted).apply()
    }

    fun customModes(context: Context): List<CustomFunMode> = CustomFunModes.decode(try {
        context.getSharedPreferences("circle_custom", 0).getString(CustomFunModes.KEY, null)
    } catch (_: ClassCastException) { null })

    @Synchronized fun upsertCustom(context: Context, id: String?, name: String,
        instructions: String): CustomFunModeWriteResult {
        CustomFunModes.validationError(name, instructions)?.let { return CustomFunModeWriteResult(error = it) }
        val current = customModes(context).toMutableList()
        val at = current.indexOfFirst { it.id == id }
        if (id != null && at < 0) return CustomFunModeWriteResult(error = "This custom mode no longer exists.")
        if (id == null && current.size >= CustomFunModes.MAX_MODES)
            return CustomFunModeWriteResult(error = "You can save up to 12 custom modes.")
        val trimmed = name.trim()
        if (CustomFunModes.builtinName(trimmed) || current.any { it.id != id && it.name.equals(trimmed, true) })
            return CustomFunModeWriteResult(error = "Choose a name that is not already in use.")
        val mode = CustomFunMode(id ?: "custom:${java.util.UUID.randomUUID()}", trimmed, instructions.trim())
        if (at < 0) current += mode else current[at] = mode
        context.getSharedPreferences("circle_custom", 0).edit()
            .putString(CustomFunModes.KEY, CustomFunModes.encode(current)).apply()
        return CustomFunModeWriteResult(mode = mode)
    }

    @Synchronized fun deleteCustom(context: Context, id: String): Boolean {
        val current = customModes(context)
        if (current.none { it.id == id }) return false
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val edit = prefs.edit().putString(CustomFunModes.KEY, CustomFunModes.encode(current.filterNot { it.id == id }))
        if (capture(context).id == id) edit.putString(KEY, FunMode.OFF.id)
        edit.apply()
        return true
    }
}
