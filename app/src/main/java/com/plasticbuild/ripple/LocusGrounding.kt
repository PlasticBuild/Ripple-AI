package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Grounding selects an area; it is not a chat model, OCR engine, or automatic online submission. */
internal object LocusGrounding {
    suspend fun find(context: Context, image: Bitmap, expression: String, progress: (String) -> Unit): LocusResult {
        check(LocusNative.available()) { "Native LOCUS is not included in this APK." }
        LocusProtocol.validateInput(image.width, image.height, image.width.toLong() * image.height * 3, expression.trim())
        val selection=LocusNpuModelManager.select(context)
        val catalog=when(selection) {
            is LocusRoutePolicy.Selection.CpuOriginal -> null
            is LocusRoutePolicy.Selection.Npu -> selection.entry.catalogId
            is LocusRoutePolicy.Selection.Unavailable -> error(selection.reason)
        }
        progress(if(catalog==null)"Using original CPU local vision…" else "Using experimental NPU local vision…")
        val client = withContext(Dispatchers.Main.immediate) { LocusWorkerClient(context,catalog) }
        return LocalVisionRuntime.withExclusiveLocalCompute(context, client) {
            withContext(Dispatchers.IO) { LocusCapture.from(image) }.use { capture ->
                client.ground(capture, expression.trim(), progress)
            }
        }
    }
}
