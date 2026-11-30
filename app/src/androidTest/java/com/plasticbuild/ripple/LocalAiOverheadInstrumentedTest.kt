package com.plasticbuild.ripple

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Draft: synthetic, model-free, opt-in. Does not call initialize/generate, open history or network. */
@RunWith(AndroidJUnit4::class)
class LocalAiOverheadInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    private fun optedIn(flag: String) {
        assumeTrue("Explicit measurement opt-in required", args.getString(flag) == "true")
        assertTrue("Never run/package this probe in a release app",
            app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    }

    @Test fun actualSyntheticImagePreparationStages(): Unit = runBlocking {
        optedIn("runLocalAiPreparation106")
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val rows = JSONArray()
        val report = report("preparation", rows).put("nativeLibraryUsed", false)
            .put("limitations", "LocalChatInput includes text validation/formatting plus Base64 decode. decodeImage is the unchanged production helper invoked reflectively; bitmap decode/resample/RGB sub-stages are not separately timed. Reflection overhead is included. Allocation stats are whole-process ART counters, not attributed/peak memory.")
        val path = File(app.filesDir, "validation/local-ai-preparation106.json")
        try {
            withTimeout(45_000) { withContext(Dispatchers.IO) {
                for ((name, width, height) in listOf(Triple("opaque512", 512, 512),
                    Triple("scaled1600", 1600, 1000), Triple("transparent8", 8, 8))) {
                    val encoded = fixture(width, height, name == "transparent8")
                    val attachment = LumoAttachment("Synthetic fixture", listOf(LumoImage(
                        Base64.encodeToString(encoded, Base64.NO_WRAP))))
                    val history = listOf(LumoMessage("user", "Describe the synthetic square.", listOf(attachment)))
                    var expectedRgb: String? = null
                    repeat(7) { sample ->
                        val counters = artStats()
                        val begin = SystemClock.elapsedRealtimeNanos()
                        val messages = LocalChatInput.messages(history, "Answer briefly.")
                        val encodedEnd = SystemClock.elapsedRealtimeNanos()
                        val bytes = messages.single().images.single()
                        val rgb = decodeActual(bytes)
                        val rgbEnd = SystemClock.elapsedRealtimeNanos()
                        val after = artStats()
                        assertArrayEquals("Base64 roundtrip must preserve exact encoded image", encoded, bytes)
                        val w = field(rgb, "width") as Int
                        val h = field(rgb, "height") as Int
                        val pixels = field(rgb, "rgb") as ByteArray
                        assertEquals(w * h * 3, pixels.size)
                        assertTrue(w in 1..768 && h in 1..768)
                        if (name == "transparent8") assertTrue("Transparent pixels composite onto white",
                            pixels.all { (it.toInt() and 255) == 255 })
                        val digest = hash(pixels)
                        if (expectedRgb == null) expectedRgb = digest else assertEquals(expectedRgb, digest)
                        rows.put(JSONObject().put("fixture", name).put("sample", sample)
                            .put("warmup", sample < 2).put("sourceWidth", width).put("sourceHeight", height)
                            .put("encodedBytes", encoded.size).put("rgbBytes", pixels.size)
                            .put("rgbWidth", w).put("rgbHeight", h).put("rgbSha256", digest)
                            .put("localChatInputMillis", (encodedEnd - begin) / 1e6)
                            .put("actualDecodeImageMillis", (rgbEnd - encodedEnd) / 1e6)
                            .put("artDelta", delta(counters, after)))
                        save(path, report)
                    }
                }
            } }
            assertEquals(21, rows.length())
            report.put("status", "complete")
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failureClass", failure.javaClass.simpleName)
            throw failure
        } finally {
            val unchanged = before == app.getSharedPreferences("circle_custom", 0).all
            report.put("preferencesUnchanged", unchanged); save(path, report)
            assertTrue("Measurement must not change app preferences", unchanged)
        }
    }

    private suspend fun decodeActual(bytes: ByteArray): Any = suspendCoroutineUninterceptedOrReturn { continuation ->
        val method = LocalVisionRuntime::class.java.getDeclaredMethod("decodeImage", ByteArray::class.java, Continuation::class.java)
        method.isAccessible = true
        try { method.invoke(LocalVisionRuntime, bytes, continuation) }
        catch (wrapped: InvocationTargetException) { throw wrapped.targetException }
    }
    private fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun artStats() = listOf("art.gc.bytes-allocated", "art.gc.gc-count", "art.gc.gc-time").associateWith {
        runCatching { Debug.getRuntimeStat(it)?.toLongOrNull() }.getOrNull()
    }
    private fun delta(before: Map<String, Long?>, after: Map<String, Long?>) = JSONObject().apply {
        before.forEach { (key, value) ->
            val end = after[key]
            put(key, if (value == null || end == null || end < value) JSONObject.NULL else end - value)
        }
    }
    private fun report(kind: String, rows: JSONArray): JSONObject {
        @Suppress("DEPRECATION") val info = app.packageManager.getPackageInfo(app.packageName, 0)
        return JSONObject().put("schema", 1).put("kind", kind).put("status", "running")
            .put("appVersionCode", info.longVersionCode).put("deviceModel", android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT).put("syntheticOnly", true)
            .put("modelLoads", 0).put("networkCalls", 0).put("cases", rows)
    }
    private fun save(path: File, report: JSONObject) {
        path.parentFile?.mkdirs()
        val atomic = AtomicFile(path); val output = atomic.startWrite()
        try { output.write(report.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        // Only fixed numeric/status metadata, not any image or response content.
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "OVERHEAD106 ${report.getString("kind")} ${report.getString("status")} rows=${report.getJSONArray("cases").length()}\n") })
    }
    private fun fixture(width: Int, height: Int, transparent: Boolean): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).apply {
                drawColor(if (transparent) Color.TRANSPARENT else Color.WHITE)
                if (!transparent) drawRect(width * .2f, height * .2f, width * .8f, height * .8f, Paint().apply { color = Color.RED })
            }
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }
}
