/*
 * Copyright (C) 2025 AKS-Labs
 */

package com.plasticbuild.ripple.data

import android.content.Context
import android.content.SharedPreferences
import com.plasticbuild.ripple.R
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class OverlayConfig(
    @SerializedName("isEnabled") val isEnabled: Boolean = true,
    @SerializedName("isEnabledInLandscape") val isEnabledInLandscape: Boolean = true,
    @SerializedName("isVisible") val isVisible: Boolean = false, // Debug visibility (colored)
    @SerializedName("activeSegmentIndex") val activeSegmentIndex: Int = -1, // Currently being edited in settings
    @SerializedName("segments") val segments: List<OverlaySegment> = listOf(OverlaySegment(width = 1080)) // Default to a common large width
)

data class OverlaySegment(
    @SerializedName("width") val width: Int = 150, // Pixels
    @SerializedName("height") val height: Int = 40, // Pixels
    @SerializedName("xOffset") val xOffset: Int = 0, // Pixels from left
    @SerializedName("yOffset") val yOffset: Int = 0, // Pixels from top
    @SerializedName("gestures") val gestures: MutableMap<GestureType, ActionType> = mutableMapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO),
    @SerializedName("gestureData") val gestureData: MutableMap<GestureType, String> = mutableMapOf(),
    @SerializedName("targetScreen") val targetScreen: Int = 0,
    @SerializedName("targetOrientation") val targetOrientation: Int = 0,
    @SerializedName("ruleReferenceWidth") val ruleReferenceWidth: Int = 0,
    @SerializedName("ruleReferenceHeight") val ruleReferenceHeight: Int = 0,
    @SerializedName("toolbarWidthDp") val toolbarWidthDp: Int = 480,
    @SerializedName("toolbarPortraitWidthDp") val toolbarPortraitWidthDp: Int = 480,
    @SerializedName("customName") val customName: String? = null,
    @SerializedName("coverNavigationButtons") val coverNavigationButtons: Boolean = false,
    // Zero preserves legacy pixel/reference geometry until a dimension is edited.
    @SerializedName("heightDp") val heightDp: Float = 0f
)

enum class GestureType {
    DOUBLE_TAP,
    LONG_PRESS,
    TRIPLE_TAP,
    SWIPE_UP,
    SWIPE_DOWN,
    SWIPE_LEFT,
    SWIPE_RIGHT
}

enum class ActionType {
    NONE,
    SCREENSHOT,
    FLASHLIGHT,
    HOME,
    BACK,
    RECENTS,
    LOCK_SCREEN,
    OPEN_NOTIFICATIONS,
    OPEN_QUICK_SETTINGS,
    CTS_AUTO,
    CTS_LENS,
    CTS_MULTI,
    SPLIT_SCREEN,
    OPEN_APP,
    SCROLL_TOP,
    SCROLL_BOTTOM,
    SCREEN_OFF,
    TOGGLE_AUTO_ROTATE,
    MEDIA_PLAY_PAUSE,
    MEDIA_NEXT,
    MEDIA_PREVIOUS
}

fun ActionType.getFriendlyName(context: Context): String = when (this) {
    ActionType.NONE -> context.getString(R.string.action_none)
    ActionType.SCREENSHOT -> context.getString(R.string.action_screenshot)
    ActionType.FLASHLIGHT -> context.getString(R.string.action_flashlight)
    ActionType.HOME -> context.getString(R.string.action_home)
    ActionType.BACK -> context.getString(R.string.action_back)
    ActionType.RECENTS -> context.getString(R.string.action_recents)
    ActionType.LOCK_SCREEN -> context.getString(R.string.action_lock_screen)
    ActionType.OPEN_NOTIFICATIONS -> context.getString(R.string.action_open_notifications)
    ActionType.OPEN_QUICK_SETTINGS -> context.getString(R.string.action_quick_settings)
    ActionType.CTS_AUTO -> context.getString(R.string.action_cts_auto)
    ActionType.CTS_LENS -> context.getString(R.string.action_cts_lens)
    ActionType.CTS_MULTI -> context.getString(R.string.action_cts_multi)
    ActionType.SPLIT_SCREEN -> context.getString(R.string.action_split_screen)
    ActionType.OPEN_APP -> context.getString(R.string.action_open_app)
    ActionType.SCROLL_TOP -> context.getString(R.string.action_scroll_top)
    ActionType.SCROLL_BOTTOM -> context.getString(R.string.action_scroll_bottom)
    ActionType.SCREEN_OFF -> context.getString(R.string.action_screen_off)
    ActionType.TOGGLE_AUTO_ROTATE -> context.getString(R.string.action_toggle_auto_rotate)
    ActionType.MEDIA_PLAY_PAUSE -> context.getString(R.string.action_media_play_pause)
    ActionType.MEDIA_NEXT -> context.getString(R.string.action_media_next)
    ActionType.MEDIA_PREVIOUS -> context.getString(R.string.action_media_previous)
}

fun GestureType.getFriendlyName(context: Context): String = when (this) {
    GestureType.DOUBLE_TAP -> context.getString(R.string.gesture_double_tap)
    GestureType.LONG_PRESS -> context.getString(R.string.gesture_long_press)
    GestureType.TRIPLE_TAP -> context.getString(R.string.gesture_triple_tap)
    GestureType.SWIPE_UP -> context.getString(R.string.gesture_swipe_up)
    GestureType.SWIPE_DOWN -> context.getString(R.string.gesture_swipe_down)
    GestureType.SWIPE_LEFT -> context.getString(R.string.gesture_swipe_left)
    GestureType.SWIPE_RIGHT -> context.getString(R.string.gesture_swipe_right)
}

/** Explicit migration preserves defaults for old JSON missing newly introduced fields. */
object OverlayConfigCodec {
    private val gson = Gson()
    fun encode(config: OverlayConfig): String = gson.toJson(config.copy(isEnabled = true, isVisible = false, isEnabledInLandscape = true))
    fun decode(raw: String?, defaults: OverlayConfig = OverlayConfig(), legacyDensity: ((Int,Int) -> Float)? = null): OverlayConfig {
        if(raw == null) return defaults
        val defaultHeight = defaults.segments.firstOrNull()?.height ?: 40
        return runCatching {
            val root = com.google.gson.JsonParser.parseString(raw).asJsonObject
            fun com.google.gson.JsonObject.int(name: String, fallback: Int) = runCatching { get(name)?.asInt ?: fallback }.getOrDefault(fallback)
            fun com.google.gson.JsonObject.text(name: String) = runCatching { get(name)?.takeUnless { it.isJsonNull }?.asString }.getOrNull()
            val elements = root.getAsJsonArray("segments") ?: return defaults
            val segments = elements.mapNotNull { element -> runCatching {
                val item = element.asJsonObject
                val gestures = if(item.has("gestures")) item.getAsJsonObject("gestures").entrySet().mapNotNull { (key,value) ->
                    runCatching { GestureType.valueOf(key) to ActionType.valueOf(value.asString) }.getOrNull()
                }.toMap().toMutableMap() else mutableMapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO)
                val data = item.getAsJsonObject("gestureData")?.entrySet()?.mapNotNull { (key,value) ->
                    runCatching { GestureType.valueOf(key) to value.asString }.getOrNull()
                }?.toMap()?.toMutableMap() ?: mutableMapOf()
                val bar = com.plasticbuild.ripple.OverlayBar.normalize(item.int("toolbarWidthDp",480))
                OverlaySegment(width=item.int("width",150).coerceAtLeast(1),height=item.int("height",defaultHeight).coerceAtLeast(1),
                    xOffset=item.int("xOffset",0).coerceAtLeast(0),yOffset=item.int("yOffset",0).coerceAtLeast(0),
                    gestures=gestures,gestureData=data,targetScreen=item.int("targetScreen",0).coerceIn(0,2),targetOrientation=item.int("targetOrientation",0).coerceIn(0,2),
                    ruleReferenceWidth=item.int("ruleReferenceWidth",0).coerceAtLeast(0),ruleReferenceHeight=item.int("ruleReferenceHeight",0).coerceAtLeast(0),
                    toolbarWidthDp=bar,toolbarPortraitWidthDp=com.plasticbuild.ripple.OverlayBar.normalize(item.int("toolbarPortraitWidthDp",bar).takeIf { it>0 } ?: bar),
                    customName=com.plasticbuild.ripple.OverlayNames.normalized(item.text("customName")),
                    // Old, absent or malformed settings must keep native buttons outside the hit area.
                    coverNavigationButtons=runCatching { item.get("coverNavigationButtons")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false }.getOrDefault(false),
                    heightDp=if (!item.has("heightDp") && legacyDensity != null)
                        legacyDensity(item.int("targetScreen",0).coerceIn(0,2),item.int("targetOrientation",0).coerceIn(0,2))
                            .takeIf { it.isFinite() && it > 0f }?.let { density -> maxOf(1f / density,
                                kotlin.math.round(item.int("height",defaultHeight).coerceAtLeast(1) / density)) } ?: 0f
                    else runCatching { item.get("heightDp")?.asFloat?.takeIf { it.isFinite() && it in 0f..10000f } ?: 0f }.getOrDefault(0f))
            }.getOrNull() }
            OverlayConfig(segments=segments,activeSegmentIndex=root.int("activeSegmentIndex",-1).takeIf { it in segments.indices } ?: -1)
        }.getOrElse { defaults }
    }
}
class OverlayConfigurationManager(context: Context) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
    private var cachedRaw: String? = null
    private var cached: OverlayConfig? = null
    fun newSegment(): OverlaySegment {
        val area = com.plasticbuild.ripple.OverlayRules.newOverlayGeometry(context)
        return OverlaySegment(width = area[0], height = area[1], xOffset = area[2], yOffset = area[3],
            ruleReferenceWidth = area[4], ruleReferenceHeight = area[5],
            heightDp = 40f)
    }
    fun getConfig(): OverlayConfig {
        val raw = com.plasticbuild.ripple.OverlayRules.load(context,prefs)
        return cached?.takeIf { cachedRaw == raw } ?: OverlayConfigCodec.decode(raw, OverlayConfig(segments = listOf(newSegment())),
            legacyDensity = { screen, orientation -> com.plasticbuild.ripple.OverlayRules.targetDensity(context,screen,orientation) })
            .also { cachedRaw=raw; cached=it }
    }
    fun saveConfig(config: OverlayConfig) = com.plasticbuild.ripple.OverlayRules.saveCurrent(context,OverlayConfigCodec.encode(config))
    fun resetConfig() = saveConfig(OverlayConfig(segments = listOf(newSegment())))
}
