package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** PDF recognition is independent of the screen Copy Text preference. */
object PdfOcrSettings {
    const val KEY = "pdf_ocr_engine"
    enum class Engine(val id: String, val label: String, internal val profile: String? = null) {
        TESSERACT("tesseract", "Tesseract (PDF default)"),
        SCREEN_FAST("screen-fast", "Screen OCR — Fast", OcrProfiles.FAST),
        SCREEN_BALANCED("screen-balanced", "Screen OCR — Balanced", OcrProfiles.BALANCED),
        SCREEN_QUALITY("screen-quality", "Screen OCR — Quality", OcrProfiles.QUALITY);

        companion object {
            fun fromId(id: String?): Engine? = entries.firstOrNull { it.id == id }
        }
    }
    /** New selections omit legacy Fast; captured launch IDs still decode exactly. */
    val choices: List<Engine> = listOf(Engine.TESSERACT, Engine.SCREEN_BALANCED, Engine.SCREEN_QUALITY)
    private fun futureSelection(engine: Engine): Engine =
        if (engine == Engine.SCREEN_FAST) Engine.SCREEN_BALANCED else engine
    private fun storedId(prefs: android.content.SharedPreferences): String? =
        try { prefs.getString(KEY, null) } catch (_: ClassCastException) { null }
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    /** Only an absent legacy extra uses the default; a supplied invalid choice fails closed. */
    internal fun forLaunch(id: String?): Engine = if (id == null) Engine.TESSERACT
        else requireNotNull(Engine.fromId(id)) { "Unknown PDF OCR engine" }
    @Suppress("DEPRECATION")
    internal fun fromLaunchIntent(intent: Intent): Engine {
        if (!intent.hasExtra(OfflinePdfWorkspace.EXTRA_OCR_ENGINE)) return Engine.TESSERACT
        val id = intent.extras?.get(OfflinePdfWorkspace.EXTRA_OCR_ENGINE)
        require(id is String) { "Invalid PDF OCR engine extra" }
        return forLaunch(id)
    }
    fun selected(context: Context): Engine {
        val prefs = WorkspaceStore.base(context).getSharedPreferences("circle_custom", 0)
        val decoded = Engine.fromId(storedId(prefs)) ?: Engine.TESSERACT
        val selected = futureSelection(decoded)
        if (selected != decoded) prefs.edit().putString(KEY, selected.id).apply()
        return selected
    }
    fun select(context: Context, engine: Engine) {
        val prefs = WorkspaceStore.base(context).getSharedPreferences("circle_custom", 0)
        val selected = futureSelection(engine)
        if (storedId(prefs) == selected.id) return
        prefs.edit().putString(KEY, selected.id).apply()
        changes.update { it + 1 }
    }
}
