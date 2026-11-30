package com.plasticbuild.ripple

import android.content.Context
import android.content.res.ColorStateList
import androidx.core.graphics.ColorUtils
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.RadioButton
import android.widget.RadioGroup
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object SearchPreloadSettings {
    private const val KEY = "prepare_other_search_engines"
    const val MODE_KEY = "search_preload_mode"
    fun mode(context: Context): SearchPreloadMode = SearchPreloadMode.fromKey(
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).all[MODE_KEY] as? String)
    fun directBackground(context: Context): Boolean = enabled(context) && mode(context) == SearchPreloadMode.DIRECT
    fun setMode(context: Context, mode: SearchPreloadMode) {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putString(MODE_KEY, mode.key).apply()
        changes.value++
    }
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    internal fun settingsRestored() { changes.value++ }
    fun enabled(context: Context): Boolean = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getBoolean(KEY, false)
    internal fun firstEnabledEngine(context: Context): String? =
        EngineSupport.orderedNames(context).firstOrNull { EngineSupport.enabled(context, it) }
    internal fun permitsWebPreparation(context: Context, selectedEngine: String): Boolean =
        directBackground(context) && !ChatRoutingSettings.localOnly(context) && EngineSupport.enabled(context, selectedEngine)
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
        changes.value++
    }
}

class SearchPreloadSettingsView(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        val padding = (16 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
        background = ThemeSupport.glassDrawable(context)
        addView(Switch(context).apply {
            text = "Prepare other search engines"
            setTextColor(ThemeSupport.text(context))
            val accent = ThemeSupport.accent(context)
            val ink = ThemeSupport.text(context)
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(ColorUtils.setAlphaComponent(ink, 90), accent, ink))
            trackTintList = ColorStateList(states, intArrayOf(ColorUtils.setAlphaComponent(ink, 35), ColorUtils.setAlphaComponent(accent, 110), ColorUtils.setAlphaComponent(ink, 65)))
            minHeight = (48 * resources.displayMetrics.density).toInt()
            isChecked = SearchPreloadSettings.enabled(context)
            setOnCheckedChangeListener { _, checked -> SearchPreloadSettings.setEnabled(context, checked) }
        }, LayoutParams(-1, -2))
        addView(RadioGroup(context).apply {
            orientation = VERTICAL
            SearchPreloadMode.entries.forEach { mode ->
                addView(RadioButton(context).apply {
                    id = android.view.View.generateViewId()
                    text = mode.title + "\n" + mode.description
                    setTextColor(ThemeSupport.text(context))
                    buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(ThemeSupport.accent(context), ThemeSupport.text(context)))
                    minHeight = (64 * resources.displayMetrics.density).toInt()
                    isChecked = SearchPreloadSettings.mode(context) == mode
                    setOnCheckedChangeListener { _, checked -> if (checked) SearchPreloadSettings.setMode(context, mode) }
                }, LayoutParams(-1, -2))
            }
        }, LayoutParams(-1, -2))
        addView(TextView(context).apply {
            text = "Local preparation is the default mode. Google AI, Brave AI and Lumo can prepare supported selections. Local AI prepares on this device when resources allow. Duck.ai and custom agents open when selected. No third-party image-sharing host is used. Typing, leaving or collapsing results stops unfinished background work; active requests take priority."
            textSize = 13f
            setTextColor(ThemeSupport.text(context))
        }, LayoutParams(-1, -2))
    }
}
