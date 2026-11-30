package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/** Reuses the already-installed built-in files. No network or user content is used. */
@RunWith(AndroidJUnit4::class)
class ImportedLocalModelInstrumentedTest {
    @Test fun realBuiltInFilesPassImportCompatibilityNativeProbeAndAtomicCommit() = runBlocking<Unit> {
        assumeTrue("Pass -e localModelImport true to run the real local import diagnostic",
            InstrumentationRegistry.getArguments().getString("localModelImport") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = LocalModelManager.installedModel(context)
        assumeTrue("Install the optional model first; no download is performed", installed != null)
        val original = installed!!
        val model = File(original.modelPath); val projector = File(original.projectorPath)
        val required = model.length() + projector.length() + 64L * 1024 * 1024
        assumeTrue("Import diagnostic needs ${required / (1024 * 1024)} MB free for its temporary private copy",
            context.noBackupFilesDir.usableSpace >= required)
        val storage = ImportedModelStorage(File(context.noBackupFilesDir, "imported-local-models"))
        val existing = storage.list().map { it.id }.toSet()
        val started = SystemClock.elapsedRealtime()
        var imported: ImportedLocalModel? = null
        val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val synthetic = try {
            Canvas(image).apply { drawColor(Color.WHITE); drawRect(16f, 16f, 80f, 80f, Paint().apply { color = Color.RED }) }
            ByteArrayOutputStream().use { output -> image.compress(Bitmap.CompressFormat.PNG, 100, output); output.toByteArray() }
        } finally { image.recycle() }
        try {
            withTimeout(300_000) {
                imported = storage.importModel("Synthetic import validation", LocalImportSource(model.length()) { model.inputStream() },
                    LocalImportSource(projector.length()) { projector.inputStream() }, progress = { phase, copied, total ->
                        if (phase == LocalImportPhase.VALIDATING) Log.i(TAG, "Validating $copied/$total bytes")
                    }) { paths ->
                    assertEquals("No new model may be advertised before validation", existing, storage.list().map { it.id }.toSet())
                    LocalVisionRuntime.initialize(context)
                    ChatHistoryOptimizer.foregroundRequest {
                        val text = LocalVisionRuntime.generate(paths.modelPath, paths.projectorPath, "Answer briefly.",
                            listOf(LocalVisionMessage("user", "Say hello.")), maxOutputTokens = 16) { }
                        val vision = LocalVisionRuntime.generate(paths.modelPath, paths.projectorPath, "Answer briefly.",
                            listOf(LocalVisionMessage("user", "Name the color of the square.", listOf(synthetic))), maxOutputTokens = 16) { }
                        Log.i(TAG, "Synthetic native probe text=$text image=$vision")
                        assertTrue(text.isNotBlank()); assertTrue(vision.isNotBlank())
                    }
                }
            }
            val record = requireNotNull(imported)
            assertEquals(LocalModelManager.files[0].sha256, record.modelSha256)
            assertEquals(LocalModelManager.files[1].sha256, record.projectorSha256)
            val paths = requireNotNull(storage.files(record.id))
            assertFalse(paths.modelPath.contains(".pending-"))
            assertEquals(model.length(), File(paths.modelPath).length())
            assertEquals(projector.length(), File(paths.projectorPath).length())
            assertEquals(original, LocalModelManager.installedModel(context))
            assertEquals(existing + record.id, storage.list().map { it.id }.toSet())
            Log.i(TAG, "Real GGUF metadata, tokenizer/template, tensor bounds, native text/vision and atomic commit passed")
        } finally {
            imported?.let { record ->
                val paths = storage.files(record.id)
                if (paths != null) {
                    LocalVisionRuntime.withModelReleased(paths.modelPath, paths.projectorPath) { storage.delete(record.id) }
                } else storage.delete(record.id)
            }
            LocalVisionRuntime.releaseIfIdle()
            assertEquals("Diagnostic must leave all original model records intact", existing, storage.list().map { it.id }.toSet())
            assertEquals(original, LocalModelManager.installedModel(context))
            Log.i(TAG, "Import diagnostic elapsed_ms=${SystemClock.elapsedRealtime() - started}; temporary imported pack removed")
        }
    }
    private companion object { const val TAG = "CTSLocalImportTest" }
}
