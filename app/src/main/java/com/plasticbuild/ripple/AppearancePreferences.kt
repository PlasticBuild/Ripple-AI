package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

enum class AppearanceMode(val id: String, val title: String) {
    SYSTEM("system", "Match system theme"), LIGHT("light", "Light"), DARK("dark", "Dark");

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

enum class AccentChoice(val title: String, val color: Int) {
    OCEAN("Ocean", 0xff2d6586.toInt()), SKY("Sky", 0xff2782c5.toInt()),
    TEAL("Teal", 0xff008577.toInt()), FOREST("Forest", 0xff507b32.toInt()),
    VIOLET("Violet", 0xff7958ba.toInt()), ROSE("Rose", 0xffb94c78.toInt()),
    TANGERINE("Tangerine", 0xffbf6633.toInt()), GOLD("Gold", 0xff997518.toInt())
}

data class AppearanceState(val mode: AppearanceMode = AppearanceMode.SYSTEM,
    val materialYou: Boolean = true, val accent: Int = AccentChoice.OCEAN.color,
    val dark: Boolean = false, val oledBlack: Boolean = true, val font: AppFont = AppFont.DEFAULT,
    val blurDp: Int = 0)

/** Appearance choices only. Missing or malformed values keep the defaults without migration writes. */
object AppearancePreferences {
    const val MODE_KEY = "cts_appearance_mode"
    const val MATERIAL_YOU_KEY = "cts_material_you"
    const val ACCENT_KEY = "cts_custom_accent"
    const val OLED_BLACK_KEY = "cts_oled_black"
    const val FONT_KEY = "cts_app_font"
    const val BLUR_KEY = "cts_backdrop_blur_dp"

    @JvmStatic fun blurDp(context: Context?): Int = try {
        (context?.getSharedPreferences("circle_custom", 0)?.getInt(BLUR_KEY, 0) ?: 0).takeIf { it in 0..32 } ?: 0
    } catch (_: ClassCastException) { 0 }

    @JvmStatic fun setBlurDp(context: Context, amount: Int) {
        require(amount in 0..32)
        context.getSharedPreferences("circle_custom", 0).edit().putInt(BLUR_KEY, amount).apply()
    }

    @JvmStatic fun mode(context: Context?): AppearanceMode {
        val id = try { context?.getSharedPreferences("circle_custom", 0)?.getString(MODE_KEY, null) }
        catch (_: ClassCastException) { null }
        return AppearanceMode.entries.firstOrNull { it.id == id } ?: AppearanceMode.SYSTEM
    }

    @JvmStatic fun materialYou(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(MATERIAL_YOU_KEY, true) ?: true
    } catch (_: ClassCastException) { true }

    @JvmStatic fun customAccent(context: Context?): Int = try {
        (context?.getSharedPreferences("circle_custom", 0)?.getInt(ACCENT_KEY, AccentChoice.OCEAN.color)
            ?: AccentChoice.OCEAN.color) or 0xff000000.toInt()
    } catch (_: ClassCastException) { AccentChoice.OCEAN.color }

    @JvmStatic fun oledBlack(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(OLED_BLACK_KEY, true) ?: true
    } catch (_: ClassCastException) { true }

    @JvmStatic fun font(context: Context?): AppFont {
        val id = try { context?.getSharedPreferences("circle_custom", 0)?.getString(FONT_KEY, null) }
        catch (_: ClassCastException) { null }
        return AppFont.fromId(id)
    }

    @JvmStatic fun setFont(context: Context, font: AppFont) {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        val saved = try { prefs.getString(FONT_KEY, null) } catch (_: ClassCastException) { null }
        // An explicit choice repairs unknown/malformed IDs; reading never writes preferences.
        if (saved != font.id) prefs.edit().putString(FONT_KEY, font.id).apply()
    }

    @JvmStatic fun isDark(context: Context?, systemDark: Boolean): Boolean = mode(context).isDark(systemDark)
    @JvmStatic fun isAppearanceKey(key: String?): Boolean = key == null || key == InterfaceTheme.KEY ||
        key == MODE_KEY || key == MATERIAL_YOU_KEY || key == ACCENT_KEY || key == OLED_BLACK_KEY || key == FONT_KEY || key == BLUR_KEY

    @JvmStatic fun setMode(context: Context, mode: AppearanceMode) {
        if (AppearancePreferences.mode(context) != mode) context.getSharedPreferences("circle_custom", 0).edit().putString(MODE_KEY, mode.id).apply()
    }
    @JvmStatic fun setMaterialYou(context: Context, enabled: Boolean) {
        if (materialYou(context) != enabled) context.getSharedPreferences("circle_custom", 0).edit().putBoolean(MATERIAL_YOU_KEY, enabled).apply()
    }
    @JvmStatic fun setCustomAccent(context: Context, color: Int) {
        val opaque = color or 0xff000000.toInt()
        if (customAccent(context) != opaque) context.getSharedPreferences("circle_custom", 0).edit().putInt(ACCENT_KEY, opaque).apply()
    }
    @JvmStatic fun setOledBlack(context: Context, enabled: Boolean) {
        if (oledBlack(context) != enabled) context.getSharedPreferences("circle_custom", 0).edit().putBoolean(OLED_BLACK_KEY, enabled).apply()
    }

    fun read(context: Context) = AppearanceState(mode(context), materialYou(context), customAccent(context), oledBlack = oledBlack(context), font = font(context), blurDp = blurDp(context))
    fun parseAccent(value: String): Int? {
        val hex = value.trim().removePrefix("#")
        return if (hex.length == 6 && hex.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' })
            hex.toLong(16).toInt() or 0xff000000.toInt() else null
    }
    fun accentHex(color: Int): String = "#%06X".format(java.util.Locale.ROOT, color and 0xffffff)
}

val LocalAppearance = staticCompositionLocalOf { AppearanceState() }

/** One disposed listener per owner; changes do not recreate the task or discard an editor draft. */
@Composable
fun rememberAppearance(): AppearanceState {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var appearance by remember(context) { mutableStateOf(AppearancePreferences.read(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (AppearancePreferences.isAppearanceKey(key)) appearance = AppearancePreferences.read(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        appearance = AppearancePreferences.read(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return appearance
}
