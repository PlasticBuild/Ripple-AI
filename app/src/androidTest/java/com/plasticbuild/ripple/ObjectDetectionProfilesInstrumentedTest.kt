package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Same public photos/negatives and threshold for each bundled detector, without an LLM. */
@RunWith(AndroidJUnit4::class)
class ObjectDetectionProfilesInstrumentedTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrument.targetContext.applicationContext
    private val classes = listOf("person", "cat", "cup", "spoon", "clock")

    @Test(timeout = 180_000) fun fastProfileDetectsPublicCatAndReportsComparableSamples() = runBlocking {
        compare(ObjectDetectionSettings.Profile.FAST)
    }

    @Test(timeout = 180_000) fun balancedProfileDetectsPublicCatAndReportsComparableSamples() = runBlocking {
        compare(ObjectDetectionSettings.Profile.BALANCED)
    }

    @Test(timeout = 180_000) fun qualityProfileDetectsPublicCatAndReportsComparableSamples() = runBlocking {
        compare(ObjectDetectionSettings.Profile.QUALITY)
    }

    private suspend fun compare(profile: ObjectDetectionSettings.Profile) {
        assumeTrue("Exclusive owned emulator and public-fixture opt-in required",
            InstrumentationRegistry.getArguments().getString("detectorProfiles") == "public-fixtures")
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val preservedKeys = setOf(ObjectDetectionSettings.KEY, ObjectDetectionSettings.PROFILE_KEY)
        val before = prefs.all.filterKeys { it in preservedKeys }
        val measurements = JSONArray()
        val report = JSONObject().put("schema", 1).put("profile", profile.id)
            .put("asset", profile.asset).put("inputSize", profile.inputSize)
            .put("scoreThreshold", LocalObjectDetector.SCORE_THRESHOLD.toDouble())
            .put("startedAtMillis", System.currentTimeMillis()).put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("deviceModel", android.os.Build.MODEL).put("publicFixturesOnly", true)
            .put("networkRequests", false).put("modelDownloads", false).put("llmCalls", false)
            .put("realDetectorInference", true).put("scoredClasses", JSONArray(classes))
            .put("measurements", measurements).put("passed", false)
            .put("limits", "Four public photos and three generated negatives; five-class diagnostic, not COCO mAP. Approximate reference boxes are not scored here. Two repeats per image are small samples. Each call creates and closes its interpreter; first request is not a cold OS-cache measurement. Emulator latency/CPU are not physical-phone speed, peak memory, battery or energy. A JUnit pass checks integrity, borrowed-image preservation, cat/blank behavior and runtime cleanup; other mistakes remain in raw counts.")
        val destination = File(app.filesDir, "validation/ripple128-detector-profile-${profile.id}.json")
        fun save() {
            destination.parentFile!!.mkdirs()
            val atomic = AtomicFile(destination)
            val out = atomic.startWrite()
            try {
                out.write(report.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(out)
            } catch (failure: Throwable) { atomic.failWrite(out); throw failure }
        }
        save()
        var measurementsCompleted = false
        try {
            ObjectDetectionSettings.setEnabled(app, true)
            ObjectDetectionSettings.setProfile(app, profile)
            assertEquals(0, LocalObjectDetector.activeSessions)
            val assetManifest = JSONObject(app.assets.open("object-detection/profiles.json")
                .bufferedReader().use { it.readText() }).getJSONArray("profiles")
            val assetPin = (0 until assetManifest.length()).map(assetManifest::getJSONObject)
                .single { it.getString("id") == profile.id }
            val modelBytes = app.assets.open(profile.asset).use { it.readBytes() }
            assertEquals(assetPin.getLong("bytes"), modelBytes.size.toLong())
            assertEquals(assetPin.getString("sha256"), sha(modelBytes))
            report.put("modelPin", assetPin).put("bundledModelBytesVerified", true)

            val manifest = JSONObject(instrument.context.assets.open("object_detection_benchmark/fixtures.json")
                .bufferedReader().use { it.readText() })
            val photos = manifest.getJSONArray("photos")
            for (index in 0 until photos.length()) {
                val source = photos.getJSONObject(index)
                val bytes = instrument.context.assets.open("object_detection_benchmark/${source.getString("asset")}")
                    .use { it.readBytes() }
                assertEquals(source.getString("sha256"), sha(bytes))
                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try {
                    val truth = source.getJSONArray("objects")
                    val expected = classes.associateWith { label ->
                        (0 until truth.length()).count { truth.getJSONObject(it).getString("label") == label }
                    }
                    repeat(2) { repetition ->
                        measure(profile, source.getString("name"), bitmap, expected, repetition, source, measurements)
                        save()
                    }
                } finally { bitmap.recycle() }
            }
            for (name in listOf("blank", "text", "decorative")) {
                val bitmap = negative(name)
                try {
                    repeat(2) { repetition ->
                        measure(profile, name, bitmap, classes.associateWith { 0 }, repetition,
                            JSONObject().put("generatedInTest", true).put("recipe", name), measurements)
                        save()
                    }
                } finally { bitmap.recycle() }
            }
            assertEquals(14, measurements.length())
            measurementsCompleted = true
        } catch (failure: Throwable) {
            report.put("failure", failure.message ?: failure.javaClass.simpleName)
            throw failure
        } finally {
            val edit = prefs.edit()
            for (key in preservedKeys) when (val value = before[key]) {
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
                null -> edit.remove(key)
                else -> error("Unexpected detector preference type")
            }
            edit.commit()
            val restored = prefs.all.filterKeys { it in preservedKeys } == before
            val released = LocalObjectDetector.activeSessions == 0
            report.put("preferencesRestoredExactly", restored)
                .put("activeSessionsAfter", LocalObjectDetector.activeSessions)
                .put("finishedAtMillis", System.currentTimeMillis())
                .put("passed", measurementsCompleted && restored && released)
            if (!restored || !released) report.put("cleanupFailure", "Detector preferences or active sessions did not restore exactly")
            save()
            assertTrue("Detector preferences must restore exactly", restored)
            assertEquals(0, LocalObjectDetector.activeSessions)
        }
    }

    private suspend fun measure(profile: ObjectDetectionSettings.Profile, name: String, bitmap: Bitmap,
        expected: Map<String, Int>, repetition: Int, source: JSONObject, measurements: JSONArray) {
        val before = pixels(bitmap)
        val cpu = Process.getElapsedCpuTime()
        val start = SystemClock.elapsedRealtime()
        val result = LocalObjectDetector.detect(app, bitmap)
        val elapsed = SystemClock.elapsedRealtime() - start
        val cpuMs = Process.getElapsedCpuTime() - cpu
        assertFalse(bitmap.isRecycled)
        assertEquals("Detector mutated borrowed $name image", before, pixels(bitmap))
        assertEquals(bitmap.width, result.width); assertEquals(bitmap.height, result.height)
        assertEquals(0, LocalObjectDetector.activeSessions)
        assertTrue(result.boxes.all { it.confidence.isFinite() && it.confidence in .5f..1f &&
            it.left >= 0f && it.top >= 0f && it.right <= 1f && it.bottom <= 1f &&
            it.right > it.left && it.bottom > it.top })
        val counts = classes.associateWith { label -> result.boxes.count { it.label == label } }
        val row = JSONObject().put("profile", profile.id).put("fixture", name).put("repetition", repetition)
            .put("source", source).put("imagePixelsSha256", before).put("borrowedImageUnchanged", true)
            .put("expectedCounts", JSONObject(expected)).put("predictedCounts", JSONObject(counts))
            .put("allScoredCountsCorrect", counts == expected)
            .put("countAbsoluteError", classes.sumOf { kotlin.math.abs(counts.getValue(it) - expected.getValue(it)) })
            .put("presenceTruePositive", classes.count { counts.getValue(it) > 0 && expected.getValue(it) > 0 })
            .put("presenceFalsePositive", classes.count { counts.getValue(it) > 0 && expected.getValue(it) == 0 })
            .put("presenceFalseNegative", classes.count { counts.getValue(it) == 0 && expected.getValue(it) > 0 })
            .put("wallElapsedMs", elapsed).put("processCpuMs", cpuMs)
            .put("detectorElapsedMs", result.elapsedMs).put("nativeInferenceMs", result.inferenceMs)
            .put("boxes", JSONArray().apply { result.boxes.forEach { box ->
                put(JSONObject().put("label", box.label).put("confidence", box.confidence.toDouble())
                    .put("left", box.left.toDouble()).put("top", box.top.toDouble())
                    .put("right", box.right.toDouble()).put("bottom", box.bottom.toDouble()))
            } })
        measurements.put(row)
        if (name == "chelsea") assertTrue("Actual public cat must be detected by ${profile.title}", counts.getValue("cat") > 0)
        if (name == "blank") assertTrue("White blank must return no boxes", result.boxes.isEmpty())
    }

    private fun negative(name: String) = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).also { image ->
        Canvas(image).apply {
            drawColor(Color.WHITE)
            if (name == "decorative") drawRect(80f, 80f, 432f, 432f, Paint().apply { color = Color.RED })
            if (name == "text") {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 48f }
                classes.forEachIndexed { index, label -> drawText(label, 40f, 80f + index * 80f, paint) }
            }
        }
    }

    private fun pixels(bitmap: Bitmap): String {
        val bytes = ByteBuffer.allocate(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(bytes)
        return sha(bytes.array())
    }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
