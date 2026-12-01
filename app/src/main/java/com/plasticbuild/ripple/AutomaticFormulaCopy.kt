package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.plasticbuild.ripple.formula.FormulaCancellation
import com.plasticbuild.ripple.formula.FormulaModelStore
import com.plasticbuild.ripple.formula.FormulaRecognizer
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Uses the installed reader after automatic selection. Never downloads or runs a second OCR pass. */
internal object AutomaticFormulaCopy {
    suspend fun read(context: Context, image: Bitmap, area: Rect,
        cancellation: FormulaCancellation, current: () -> Boolean): String = withContext(Dispatchers.IO) {
        LocalVisionRuntime.withAuxiliaryLocalCompute {
            ensureActive(); cancellation.check()
            if (!current()) throw IOException("Capture selection changed")
            val memory = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
            if (memory.lowMemory || memory.availMem < 1024L * 1024 * 1024)
                throw IOException("Formula reader memory unavailable")
            // recognize() acquires and verifies the model once. isInstalled() would hash it twice.
            val result = FormulaRecognizer(FormulaModelStore(context.noBackupFilesDir.toPath()))
                .recognize(image, Rect(area), cancellation, { current() }, object : FormulaRecognizer.Progress {
                    override fun phase(phase: FormulaRecognizer.Phase) = Unit
                })
            ensureActive(); cancellation.check()
            result.latex
        }
    }
}
