package com.plasticbuild.ripple

import android.graphics.Bitmap
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.data.SearchEngine
import com.plasticbuild.ripple.data.isNativeChat

/**
 * Ghost capture stays in owned conversations; public image-search pages cannot receive it.
 * Lumo can still be online: its conversation must carry Ghost ownership and the existing
 * description-only/fresh-search-approval policy. This selection grants no online permission.
 */
internal object CaptureGhostPolicy {
    fun allowedEngines(engines: List<SearchEngine>, ghost: Boolean): List<SearchEngine> =
        if (!ghost) engines else engines.filter { it.isNativeChat }.ifEmpty { listOf(SearchEngine.LocalAI) }

    /** Revalidate an old selected engine whenever the capture's privacy boundary changes. */
    fun destination(requested: SearchEngine, available: List<SearchEngine>, ghost: Boolean): SearchEngine? {
        val allowed = allowedEngines(available, ghost)
        return requested.takeIf { it in allowed } ?: if (ghost) allowed.first() else null
    }

    fun permitsExternalContent(ghost: Boolean): Boolean = !ghost
    fun permitsPassivePreparation(ghost: Boolean, bitmap: Bitmap? = null): Boolean =
        !ghost && !BitmapRepository.passivePreparationSuppressed(bitmap)

    /** Recheck at the actual preparation call after OCR/other suspended work. */
    fun <T> preparePassively(ghost: Boolean, bitmap: Bitmap?, prepare: () -> T): T? =
        if (bitmap != null && bitmap === BitmapRepository.getScreenshot() && permitsPassivePreparation(ghost, bitmap)) prepare() else null
}
