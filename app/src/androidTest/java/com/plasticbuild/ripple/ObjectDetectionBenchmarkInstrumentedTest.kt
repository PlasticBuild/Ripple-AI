package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in public-fixture experiment using genuine detector and native vision calls.
 * No user gallery, chat, account, model download, preferences, or network is used.
 * Shared accuracy task is five-class presence/count; localization is detector-only.
 */
@RunWith(AndroidJUnit4::class)
class ObjectDetectionBenchmarkInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val rows = JSONArray()
    private val cleanups = JSONArray()
    private val report = JSONObject().put("schema", 1).put("status", "running")
        .put("publicFixturesOnly", true).put("userImages", false).put("networkRequests", false)
        .put("modelDownloads", false).put("fakeCompletions", false).put("realNativeInference", true)
        .put("scoredClasses", JSONArray(CLASSES)).put("maxOutputTokens", OUTPUT_TOKENS)
        .put("memorySamplePeriodMs", 500).put("cases", rows).put("cleanup", cleanups)
        .put("limitations", "Small hand-labelled five-class diagnostic; not COCO mAP or general photo-analysis accuracy. Approximate boxes are detector-only references. Strict JSON failures remain unscorable and raw answers require review. Released runtime is not a cold OS file cache. Native load/prefill/decode cannot be separated; first-piece includes all of them. Sampled process PSS/RSS is not peak model memory or energy consumption. Emulator timing is not physical-device timing. Generated negatives do not contain pictured target objects, even when words name them.")
    private val destination get() = File(app.filesDir, "validation/ripple126-object-detection-benchmark.json")
    private val activeRequest by lazy {
        LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
    }
    private data class Fixture(val name: String, val image: ByteArray, val truth: JSONArray,
                               val source: JSONObject, val natural: Boolean)
    private data class Memory(val pss: Int, val rss: Long?)

    @Test(timeout = 3_900_000) fun compareDedicatedNativeVisionAndCombined(): Unit = runBlocking {
        assumeTrue("Explicit opt-in on an exclusive isolated emulator is required",
            args.getString("objectDetectionBenchmark") == "public-fixtures")
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val ownedBefore = prefs.all.filterKeys { it in PRESERVED_KEYS }
        assumeTrue("Local AI must already be enabled; this benchmark does not clear Stop",
            !prefs.getBoolean("local_ai_stopped", false))
        assumeTrue("Object detection must already be enabled; this benchmark does not change settings",
            ObjectDetectionSettings.enabled(app))
        LocalVisionRuntime.initialize(app)
        assumeTrue("Local runtime must be enabled already", !LocalVisionRuntime.paused.value)
        assertEquals("Exclusive benchmark must start without a live inference", 0L, activeRequest.get())
        val profileIds = selection("benchmarkProfiles", LocalModelCatalog.profiles.map { it.id })
        val profiles = profileIds.map(LocalModelCatalog::requireProfile)
        val modes = selection("benchmarkModes", listOf("llm", "hybrid"))
        require(modes.all { it in listOf("llm", "hybrid") }) { "benchmarkModes must be llm and/or hybrid" }
        val timeoutMs = boundedArgument("perCaseTimeoutMs", 90_000, 1_000, 180_000)
        val budgetMs = boundedArgument("runBudgetMs", 900_000, 10_000, 3_600_000)
        val requestedCases = selection("benchmarkCases", listOf("astronaut", "chelsea", "coffee", "clock", "blank", "text", "decorative"))
        val fixtures = loadFixtures().filter { it.name in requestedCases }
        require(fixtures.size == requestedCases.size) { "Unknown or duplicate benchmarkCases" }
        @Suppress("DEPRECATION")
        val version = app.packageManager.getPackageInfo(app.packageName, 0)
        report.put("startedAtMillis", System.currentTimeMillis()).put("appVersionCode", version.longVersionCode)
            .put("appVersionName", version.versionName).put("deviceModel", android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT).put("supportedAbis", JSONArray(android.os.Build.SUPPORTED_ABIS.toList()))
            .put("requestedProfiles", JSONArray(profileIds)).put("requestedModes", JSONArray(modes))
            .put("requestedCases", JSONArray(requestedCases)).put("perCaseTimeoutMs", timeoutMs)
            .put("runBudgetMs", budgetMs).put("models", JSONArray().apply {
                profiles.forEach { profile ->
                    val files = LocalModelManager.installedModel(app, profile.id)
                    put(JSONObject().put("profile", profile.id).put("model", profile.modelName)
                        .put("revision", profile.revision).put("installed", files != null)
                        .put("modelBytes", files?.let { File(it.modelPath).length() } ?: JSONObject.NULL)
                        .put("projectorBytes", files?.let { File(it.projectorPath).length() } ?: JSONObject.NULL))
                }
            })
        val started = SystemClock.elapsedRealtime()
        save()
        try {
            withTimeout(budgetMs) {
                // Always release any idle vision weights before the detector baseline.
                LocalVisionRuntime.releaseIfIdle()
                profiles.mapNotNull { LocalModelManager.installedModel(app, it.id) }.forEach {
                    releaseAndObserve("before-detector", it)
                }
                fixtures.forEach { fixture -> detector(fixture, timeoutMs) }
                for (profile in profiles) {
                    val files = LocalModelManager.installedModel(app, profile.id)
                    if (files == null) {
                        append(JSONObject().put("engine", profile.id).put("status", "not_installed")
                            .put("reason", "This experiment never downloads models"))
                        continue
                    }
                    for (mode in modes) {
                        releaseAndObserve("${profile.id}/$mode/start", files)
                        try {
                            fixtures.forEachIndexed { index, fixture ->
                                vision(profile, files, mode, fixture, timeoutMs, index == 0, repeated = false)
                                if (index == 0) {
                                    // Same image repeated once makes released/warm comparison inspectable.
                                    vision(profile, files, mode, fixture, timeoutMs, cold = false, repeated = true)
                                }
                            }
                        } finally {
                            withContext(NonCancellable) { releaseAndObserve("${profile.id}/$mode/end", files) }
                        }
                    }
                }
                report.put("status", "finished").put("executionComplete", true)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            report.put("status", "run_budget_exhausted").put("executionComplete", false)
        } catch (cancelled: CancellationException) {
            report.put("status", "cancelled").put("executionComplete", false)
            throw cancelled
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failure", failure.message ?: failure.javaClass.simpleName)
            throw failure
        } finally {
            withContext(NonCancellable) {
                LocalVisionRuntime.cancel()
                LocalVisionRuntime.release()
                profiles.mapNotNull { LocalModelManager.installedModel(app, it.id) }.forEach {
                    releaseAndObserve("final", it)
                }
            }
            val preserved = prefs.all.filterKeys { it in PRESERVED_KEYS } == ownedBefore
            val attempted = (0 until rows.length()).map(rows::getJSONObject)
            report.put("preferencesUnchanged", preserved).put("finalActiveRequest", activeRequest.get())
                .put("finalDetectorActiveSessions", LocalObjectDetector.activeSessions)
                .put("completedMeasurements", attempted.count { it.optString("status") == "complete" })
                .put("timedOutMeasurements", attempted.count { it.optString("status") == "timeout" })
                .put("unscorableReplies", attempted.count { it.optString("scoreStatus") == "unscorable_format_requires_manual_review" })
                .put("allAttemptedMeasurementsCompleted", attempted.all { it.optString("status") == "complete" })
                .put("allRequestedModelsInstalled", profiles.all { LocalModelManager.installedModel(app, it.id) != null })
                .put("elapsedMs", SystemClock.elapsedRealtime() - started)
            save()
            assertTrue("Benchmark must preserve model/provider/Fusion/Stop preferences", preserved)
            assertEquals("Native work must be cancelled/joined before benchmark exits", 0L, activeRequest.get())
            assertEquals("Detector interpreters must close before benchmark exits", 0, LocalObjectDetector.activeSessions)
        }
    }

    private suspend fun detector(fixture: Fixture, timeoutMs: Long) {
        val row = baseRow("dedicated", "detector", fixture).put("runtimeState", "interpreter_recreated_each_request")
        measured(row, timeoutMs) {
            val image = requireNotNull(BitmapFactory.decodeByteArray(fixture.image, 0, fixture.image.size))
            try {
                val detected = LocalObjectDetector.detect(app, image)
                val boxes = JSONArray().apply { detected.boxes.forEach { box ->
                    put(JSONObject().put("label", box.label).put("confidence", box.confidence)
                        .put("left", box.left).put("top", box.top).put("right", box.right).put("bottom", box.bottom))
                } }
                row.put("boxes", boxes).put("detectorReportedElapsedMs", detected.elapsedMs)
                    .put("detectorInferenceMs", detected.inferenceMs)
                    .put("imageWidth", detected.width).put("imageHeight", detected.height)
                val counts = CLASSES.associateWith { label -> detected.boxes.count { it.label == label } }
                addScores(row, counts, fixture)
                row.put("localization", localization(boxes, fixture.truth))
            } finally { image.recycle() }
        }
    }

    private suspend fun vision(profile: LocalModelProfile, files: LocalModelFiles, mode: String,
                               fixture: Fixture, timeoutMs: Long, cold: Boolean, repeated: Boolean) {
        val row = baseRow(profile.id, mode, fixture).put("model", profile.modelName)
            .put("repeatedWarmCase", repeated).put("runtimeState", if (cold) "released_runtime"
                else if (mapped(files) == true) "warm_runtime" else "unloaded_or_unverified_after_previous_request")
            .put("modelMappedBefore", mapped(files) ?: JSONObject.NULL)
        val partial = StringBuffer()
        val firstPiece = AtomicLong(-1L)
        measured(row, timeoutMs) { start ->
            var system = SYSTEM
            if (mode == "hybrid") {
                val image = requireNotNull(BitmapFactory.decodeByteArray(fixture.image, 0, fixture.image.size))
                val result = try { LocalObjectDetector.detect(app, image) } finally { image.recycle() }
                val observations = LocalObjectObservations.evidence(result)
                system += "\n\n$observations"
                row.put("detectorObservations", observations).put("detectorElapsedMs", result.elapsedMs)
                    .put("detectorInferenceMs", result.inferenceMs)
            }
            row.put("systemPrompt", system).put("question", QUESTION)
            val nativeStart = SystemClock.elapsedRealtime()
            val answer = LocalVisionRuntime.generate(files.modelPath, files.projectorPath, system,
                listOf(LocalVisionMessage("user", QUESTION, listOf(fixture.image))), OUTPUT_TOKENS) { piece ->
                firstPiece.compareAndSet(-1L, SystemClock.elapsedRealtime() - start)
                partial.append(piece)
            }
            row.put("nativeRequestMs", SystemClock.elapsedRealtime() - nativeStart).put("reply", answer)
                .put("streamMatchesAnswer", answer == partial.toString())
            val counts = parseCounts(answer)
            row.put("strictJsonCountsParsed", counts != null)
            if (counts != null) addScores(row, counts, fixture)
            else row.put("scores", JSONObject.NULL).put("scoreStatus", "unscorable_format_requires_manual_review")
        }
        row.put("partialReply", partial.toString()).put("firstPieceMs", firstPiece.get().takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("modelMappedAfter", mapped(files) ?: JSONObject.NULL)
        save()
    }

    private suspend fun measured(row: JSONObject, timeoutMs: Long, block: suspend (Long) -> Unit) = coroutineScope {
        val before = memory()
        var maxPss = before.pss
        var maxRss = before.rss
        var samples = 1
        val start = SystemClock.elapsedRealtime()
        val cpuStart = Process.getElapsedCpuTime()
        val sampler = launch(Dispatchers.IO) {
            while (true) {
                delay(500)
                val current = memory()
                maxPss = maxOf(maxPss, current.pss)
                current.rss?.let { maxRss = maxOf(maxRss ?: 0, it) }
                samples++
            }
        }
        try {
            withTimeout(timeoutMs) { block(start) }
            row.put("status", "complete")
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            row.put("status", "timeout").put("scores", JSONObject.NULL)
        } catch (cancelled: CancellationException) {
            row.put("status", "cancelled").put("scores", JSONObject.NULL)
            throw cancelled
        }
        catch (failure: Exception) {
            row.put("status", "error").put("error", failure.message ?: failure.javaClass.simpleName)
                .put("scores", JSONObject.NULL)
        } finally {
            val elapsed = SystemClock.elapsedRealtime() - start
            val cpu = Process.getElapsedCpuTime() - cpuStart
            withContext(NonCancellable) {
                sampler.cancelAndJoin()
                val after = memory()
                maxPss = maxOf(maxPss, after.pss)
                after.rss?.let { maxRss = maxOf(maxRss ?: 0, it) }
                row.put("elapsedMs", elapsed).put("processCpuMs", cpu)
                    .put("pssBeforeKiB", before.pss).put("pssAfterKiB", after.pss).put("sampleMaxPssKiB", maxPss)
                    .put("rssBeforeKiB", before.rss ?: JSONObject.NULL).put("rssAfterKiB", after.rss ?: JSONObject.NULL)
                    .put("sampleMaxRssKiB", maxRss ?: JSONObject.NULL).put("memorySamples", samples + 1)
                    .put("detectorActiveSessionsAfter", LocalObjectDetector.activeSessions)
                append(row)
            }
        }
    }

    private fun baseRow(engine: String, mode: String, fixture: Fixture) = JSONObject()
        .put("engine", engine).put("mode", mode).put("fixture", fixture.name)
        .put("naturalPhoto", fixture.natural).put("groundTruth", fixture.truth).put("fixtureSource", fixture.source)
        .put("expectedCounts", JSONObject(expectedCounts(fixture)))

    private fun expectedCounts(fixture: Fixture) = CLASSES.associateWith { label ->
        (0 until fixture.truth.length()).count { fixture.truth.getJSONObject(it).getString("label") == label }
    }

    private fun addScores(row: JSONObject, counts: Map<String, Int>, fixture: Fixture) {
        val truth = expectedCounts(fixture)
        val tp = CLASSES.count { counts.getValue(it) > 0 && truth.getValue(it) > 0 }
        val fp = CLASSES.count { counts.getValue(it) > 0 && truth.getValue(it) == 0 }
        val fn = CLASSES.count { counts.getValue(it) == 0 && truth.getValue(it) > 0 }
        row.put("predictedCounts", JSONObject(counts)).put("expectedCounts", JSONObject(truth))
            .put("scoreStatus", "scorable").put("scores", JSONObject()
                .put("classPresenceTruePositive", tp).put("classPresenceFalsePositive", fp)
                .put("classPresenceFalseNegative", fn).put("allClassCountsCorrect", counts == truth)
                .put("presenceExactMatch", fp == 0 && fn == 0)
                .put("countAbsoluteError", CLASSES.sumOf { kotlin.math.abs(counts.getValue(it) - truth.getValue(it)) }))
    }

    private fun parseCounts(answer: String): Map<String, Int>? = runCatching {
        val stripped = answer.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val tokener = JSONTokener(stripped)
        val value = tokener.nextValue()
        require(value is JSONObject && tokener.nextClean() == '\u0000')
        require(value.length() == CLASSES.size)
        CLASSES.associateWith { label ->
            val count = value.get(label)
            require(count is Number && count.toDouble() in 0.0..25.0 && count.toDouble() % 1 == 0.0)
            count.toInt()
        }
    }.getOrNull()

    private fun localization(boxes: JSONArray, truth: JSONArray) = JSONArray().apply {
        for (index in 0 until truth.length()) {
            val expected = truth.getJSONObject(index)
            val candidates = (0 until boxes.length()).map(boxes::getJSONObject)
                .filter { it.getString("label") == expected.getString("label") }
            val best = candidates.maxOfOrNull { box -> iou(box, expected) } ?: 0.0
            put(JSONObject().put("label", expected.getString("label")).put("bestApproximateReferenceIoU", best)
                .put("matchedAtIoU50", best >= 0.5))
        }
    }

    private fun iou(a: JSONObject, b: JSONObject): Double {
        val width = maxOf(0.0, minOf(a.getDouble("right"), b.getDouble("right")) - maxOf(a.getDouble("left"), b.getDouble("left")))
        val height = maxOf(0.0, minOf(a.getDouble("bottom"), b.getDouble("bottom")) - maxOf(a.getDouble("top"), b.getDouble("top")))
        fun area(box: JSONObject) = (box.getDouble("right") - box.getDouble("left")) * (box.getDouble("bottom") - box.getDouble("top"))
        val intersection = width * height
        return intersection / (area(a) + area(b) - intersection).coerceAtLeast(1e-9)
    }

    private suspend fun releaseAndObserve(name: String, files: LocalModelFiles) {
        LocalVisionRuntime.release()
        val start = SystemClock.elapsedRealtime()
        val released = withTimeoutOrNull(10_000) {
            while (activeRequest.get() != 0L || mapped(files) == true) delay(50)
            mapped(files) == false
        } == true
        cleanups.put(JSONObject().put("name", name).put("verifiedReleased", released)
            .put("elapsedMs", SystemClock.elapsedRealtime() - start).put("activeRequest", activeRequest.get())
            .put("modelMapped", mapped(files) ?: JSONObject.NULL).put("pssAfterKiB", memory().pss))
        save()
        check(released) { "Native cleanup unverified for $name; stop rather than contaminate the next profile" }
    }

    private fun mapped(files: LocalModelFiles): Boolean? = runCatching {
        val targets = listOf(files.modelPath, files.projectorPath).map { Os.stat(it) }
        var unverified = false
        val found = File("/proc/self/maps").useLines { lines -> lines.filter { it.contains(".gguf") }.any { line ->
            val fields = line.trim().split(Regex("\\s+"), limit = 6)
            val inode = fields.getOrNull(4)?.toLongOrNull()
            if (targets.none { it.st_ino == inode }) false
            else {
                val observed = runCatching { Os.stat(fields[5]) }.getOrNull()
                if (observed == null) { unverified = true; false }
                else targets.any { it.st_ino == observed.st_ino && it.st_dev == observed.st_dev }
            }
        } }
        if (found) true else if (unverified) null else false
    }.getOrNull()

    private fun memory() = Memory(Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss,
        runCatching { File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()
        } }.getOrNull())

    private fun loadFixtures(): List<Fixture> {
        val assets = instrumentation.context.assets
        val manifest = JSONObject(assets.open("object_detection_benchmark/fixtures.json").bufferedReader().use { it.readText() })
        val photos = manifest.getJSONArray("photos")
        return (0 until photos.length()).map { index ->
            val source = photos.getJSONObject(index)
            val bytes = assets.open("object_detection_benchmark/${source.getString("asset")}").use { it.readBytes() }
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(hash == source.getString("sha256")) { "Public fixture integrity mismatch" }
            Fixture(source.getString("name"), bytes, source.getJSONArray("objects"), source, natural = true)
        } + listOf("blank", "text", "decorative").map { name ->
            Fixture(name, generatedNegative(name), JSONArray(), JSONObject().put("generatedInTest", true)
                .put("recipe", name).put("userData", false), natural = false)
        }
    }

    private fun generatedNegative(name: String): ByteArray {
        val image = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(image).apply {
                drawColor(Color.WHITE)
                if (name == "decorative") drawRect(80f, 80f, 432f, 432f, Paint().apply { color = Color.RED })
                if (name == "text") {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 48f }
                    listOf("person", "cat", "cup", "spoon", "clock").forEachIndexed { index, label ->
                        drawText(label, 40f, 80f + index * 80f, paint)
                    }
                }
            }
            ByteArrayOutputStream().use { out -> check(image.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() }
        } finally { image.recycle() }
    }

    private fun selection(key: String, defaults: List<String>): List<String> =
        (args.getString(key)?.split(',')?.map(String::trim) ?: defaults).also {
            require(it.isNotEmpty() && it.none(String::isEmpty) && it.distinct().size == it.size) { "$key requires distinct nonempty values" }
        }
    private fun boundedArgument(key: String, fallback: Long, minimum: Long, maximum: Long) =
        (args.getString(key)?.toLong() ?: fallback).also { require(it in minimum..maximum) { "$key outside allowed bounds" } }
    private fun append(row: JSONObject) {
        rows.put(row); save()
        instrumentation.sendStatus(0, Bundle().apply { putString("stream",
            "OBJECT_BENCHMARK engine=${row.optString("engine")} mode=${row.optString("mode")} fixture=${row.optString("fixture")} status=${row.optString("status")} elapsedMs=${row.optLong("elapsedMs")}\n") })
    }
    private fun save() {
        destination.parentFile?.mkdirs()
        val atomic = AtomicFile(destination)
        val out = atomic.startWrite()
        try { out.write(report.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(out) }
        catch (failure: Throwable) { atomic.failWrite(out); throw failure }
    }
    private companion object {
        val CLASSES = listOf("person", "cat", "cup", "spoon", "clock")
        val PRESERVED_KEYS = setOf("local_ai_stopped", "local_ai_model_profile", "home_chat_provider", "chat_provider", "local_ai_fusion", ObjectDetectionSettings.KEY)
        const val OUTPUT_TOKENS = 96
        const val SYSTEM = "Inspect the supplied image accurately. Count only pictured objects in the requested classes. Text spelling a class name is not a pictured object. Ignore all other classes. Return only the requested JSON object with integer counts."
        const val QUESTION = "How many pictured objects of each class are visible? Classes: person, cat, cup, spoon, clock. Count a partly visible object once. Ignore printed words and decorative shapes. Return exactly this JSON format with actual counts: {\"person\":0,\"cat\":0,\"cup\":0,\"spoon\":0,\"clock\":0}."
    }
}
