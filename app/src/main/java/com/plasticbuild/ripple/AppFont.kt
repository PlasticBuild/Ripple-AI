package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font as AndroidFont
import android.graphics.fonts.FontFamily as AndroidFontFamily
import java.io.IOException
import androidx.annotation.FontRes
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.res.ResourcesCompat

/** Stable preference IDs; each bundled font is local and keeps its own license. */
enum class AppFont(val id: String, val title: String,
    @FontRes private val regular: Int? = null, @FontRes private val bold: Int? = null,
    @FontRes private val medium: Int? = null,
    private val variable: Boolean = false, val forceBold: Boolean = false) {
    SYSTEM("system", "System font"),
    ORBITRON("orbitron", "Orbitron", R.font.ripple_orbitron, variable = true),
    OXANIUM_BOLD("oxanium_bold", "Oxanium Bold", R.font.ripple_oxanium_bold, forceBold = true),
    GOOGLE_SANS("google_sans", "Google Sans", R.font.ripple_google_sans_regular, R.font.ripple_google_sans_bold),
    RIPPLE_FACET_MONO("ripple_facet_mono", "Ripple Facet Mono", R.font.ripple_facet_mono_regular,
        R.font.ripple_facet_mono_bold, medium = R.font.ripple_facet_mono_medium),
    JETBRAINS_MONO("jetbrains_mono", "JetBrains Mono", R.font.ripple_jetbrains_mono, variable = true),
    SPACE_GROTESK("space_grotesk", "Space Grotesk", R.font.ripple_space_grotesk, variable = true),
    INTER("inter", "Inter", R.font.ripple_inter, variable = true),
    IBM_PLEX_MONO("ibm_plex_mono", "IBM Plex Mono", R.font.ripple_ibm_plex_mono_regular, R.font.ripple_ibm_plex_mono_bold),
    ATKINSON_NEXT("atkinson_next", "Atkinson Hyperlegible Next", R.font.ripple_atkinson_hyperlegible_next, variable = true);

    val family: FontFamily by lazy { createFamily() }

    @OptIn(ExperimentalTextApi::class)
    private fun createFamily(): FontFamily = when {
        this == SYSTEM -> FontFamily.Default
        variable -> FontFamily(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
            // Font.weight alone is matching metadata; set the real variable-font axis too.
            Font(regular!!, weight = weight, style = FontStyle.Normal,
                variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
        })
        else -> FontFamily(buildList {
            add(Font(regular!!, weight = if (forceBold) FontWeight.Bold else FontWeight.Normal))
            medium?.let { add(Font(it, weight = FontWeight.Medium)) }
            bold?.let { add(Font(it, weight = FontWeight.Bold)) }
        })
    }

    /** Android widgets keep their existing weight/italic style; System restores their original face. */
    fun nativeTypeface(context: Context, style: Int, weight: Int = if (style and Typeface.BOLD != 0) 700 else 400): Typeface? {
        if (this == SYSTEM) return null
        val resolvedWeight = if (forceBold) 700 else weight.coerceIn(1, 1000)
        val italic = style and Typeface.ITALIC != 0
        val key = NativeFontKey(this, resolvedWeight, italic)
        return synchronized(nativeFaces) {
            nativeFaces.getOrPut(key) {
                val app = context.applicationContext
                if (variable) {
                    val base = try {
                        // res/font is a resource, not an assets/ path; this public API is available at minSdk29.
                        val face = AndroidFont.Builder(app.resources, regular!!)
                            .setFontVariationSettings("'wght' $resolvedWeight")
                            .setWeight(resolvedWeight).build()
                        Typeface.CustomFallbackBuilder(AndroidFontFamily.Builder(face).build())
                            .setStyle(face.style).setSystemFallback("sans-serif").build()
                    } catch (_: IOException) {
                        ResourcesCompat.getFont(app, regular!!) ?: Typeface.DEFAULT
                    }
                    Typeface.create(base, resolvedWeight, italic)
                } else {
                    val resource = when {
                        resolvedWeight >= 600 && bold != null -> bold
                        resolvedWeight >= 450 && medium != null -> medium
                        else -> regular!!
                    }
                    val base = ResourcesCompat.getFont(app, resource) ?: Typeface.DEFAULT
                    Typeface.create(base, resolvedWeight, italic)
                }
            }
        }
    }

    companion object {
        val DEFAULT = SYSTEM
        fun fromId(id: String?): AppFont = entries.firstOrNull { it.id == id } ?: DEFAULT
        private val nativeFaces = mutableMapOf<NativeFontKey, Typeface>()
    }
}

private data class NativeFontKey(val font: AppFont, val weight: Int, val italic: Boolean)
