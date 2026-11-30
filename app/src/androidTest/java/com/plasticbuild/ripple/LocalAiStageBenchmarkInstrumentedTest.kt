package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exclusive, opt-in synthetic benchmark. It never opens a chat, gallery, provider or network.
 * Runtime time includes validation, lock wait, image preparation, native load/prefill/decode.
 * Raw streaming equality applies to LocalVisionRuntime directly, before the separate output
 * guard and without provider/delegation envelope handling. It is not a user-visible chat assertion.
 */
@RunWith(AndroidJUnit4::class)
class LocalAiStageBenchmarkInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val rows = JSONArray()
    // Emulated or heavily loaded devices can need longer than 20 s for a released-runtime load.
    private val caseTimeoutMillis = InstrumentationRegistry.getArguments()
        .getString("caseTimeoutMillis")?.toLongOrNull()?.coerceIn(5_000, 600_000) ?: 20_000L
    private val runBudgetMillis = InstrumentationRegistry.getArguments()
        .getString("runBudgetMillis")?.toLongOrNull()?.coerceIn(30_000, 3_600_000) ?: 245_000L
    private val report = JSONObject().put("schema", 1).put("status", "running")
        .put("syntheticOnly", true).put("networkRequests", 0)
        .put("resultLayer", "LocalVisionRuntime raw output; guard classification measured separately")
        .put("nativeChanges", false).put("maxOutputTokens", 16)
        .put("mappingProbe", "Device/inode identity of GGUF mappings in the private :inference worker; Android bind-mount path aliases are equivalent")
        .put("perCaseTimeoutMillis", caseTimeoutMillis).put("runBudgetMillis", runBudgetMillis)
        .put("cases", rows)
        .put("limitations", "Single-pass diagnostic, not a speed benchmark. Released runtime is not a cold OS file cache. First piece is not a token counter. Sampled PSS is not peak memory. UI_HIDDEN is an explicit component callback, not a real Home gesture. Internal native stages are not separated.")
    private val destination get() = File(app.filesDir, "validation/local-ai-stage-benchmark.json")
    private val activeRequest by lazy {
        LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
    }

    @Test fun evidenceRequiresObservedCancellationAndRecoveryForEachProfile() {
        assertTrue(localAiStageEvidenceComplete(completeEvidence("balanced"), "balanced"))
        assertFalse(localAiStageEvidenceComplete(completeEvidence("balanced"), "quality"))
        listOf("no_active_work_observed", "skipped", "error").forEach { status ->
            val fixture = completeEvidence("balanced")
            fixture.getJSONObject(5).put("status", status)
            assertFalse(status, localAiStageEvidenceComplete(fixture, "balanced"))
        }
        val recoveryFailure = completeEvidence("balanced")
        recoveryFailure.getJSONObject(4).put("status", "timeout")
        assertFalse(localAiStageEvidenceComplete(recoveryFailure, "balanced"))
        val notObserved = completeEvidence("balanced")
        notObserved.getJSONObject(5).remove("activeBeforeCancel")
        assertFalse(localAiStageEvidenceComplete(notObserved, "balanced"))
        val stillActive = completeEvidence("balanced")
        stillActive.getJSONObject(5).put("activeAfterJoin", 1L)
        assertFalse(localAiStageEvidenceComplete(stillActive, "balanced"))
    }

    @Test fun evidenceRequiresVerifiedLoadedToReleasedTransition() {
        listOf("skipped", "unverified_or_timeout").forEach { status ->
            val fixture = completeEvidence("balanced")
            fixture.getJSONObject(6).put("status", status)
            assertFalse(status, localAiStageEvidenceComplete(fixture, "balanced"))
        }
        listOf("modelMappedBefore", "modelMappedAfter", "activeAfterRelease").forEach { key ->
            val fixture = completeEvidence("balanced")
            fixture.getJSONObject(6).put(key, JSONObject.NULL)
            assertFalse(key, localAiStageEvidenceComplete(fixture, "balanced"))
        }
        val alreadyUnloaded = completeEvidence("balanced")
        alreadyUnloaded.getJSONObject(6).put("modelMappedBefore", false)
        assertFalse(localAiStageEvidenceComplete(alreadyUnloaded, "balanced"))
        val stillMapped = completeEvidence("balanced")
        stillMapped.getJSONObject(6).put("modelMappedAfter", true)
        assertFalse(localAiStageEvidenceComplete(stillMapped, "balanced"))
        val stillActive = completeEvidence("balanced")
        stillActive.getJSONObject(6).put("activeAfterRelease", 1L)
        assertFalse(localAiStageEvidenceComplete(stillActive, "balanced"))
    }

    @Test fun textOnlyEvidenceSkipsPhotoCasesButKeepsEverySafetyStage() {
        val fixture = JSONArray().apply {
            listOf("text_released_runtime", "text_warm", "post_cancel_hello")
                .forEach { put(JSONObject().put("profile", "text_lfm3_17b_q4").put("case", it).put("status", "complete")) }
            listOf("photo_released_runtime", "photo_warm")
                .forEach { put(JSONObject().put("profile", "text_lfm3_17b_q4").put("case", it).put("status", "not_applicable")) }
            put(JSONObject().put("profile", "text_lfm3_17b_q4").put("case", "request_cancel")
                .put("status", "cancelled_active_runtime").put("activeBeforeCancel", true).put("activeAfterJoin", 0L))
            put(JSONObject().put("profile", "text_lfm3_17b_q4").put("case", "simulated_ui_hidden_release")
                .put("status", "released").put("modelMappedBefore", true).put("modelMappedAfter", false)
                .put("activeAfterRelease", 0L))
        }
        assertTrue(localAiStageEvidenceComplete(fixture, "text_lfm3_17b_q4"))
        // A text-only run that wrongly records a photo attempt as anything but not_applicable is not evidence.
        val wrongPhoto = JSONArray(fixture.toString())
        wrongPhoto.getJSONObject(3).put("status", "complete")
        assertFalse(localAiStageEvidenceComplete(wrongPhoto, "text_lfm3_17b_q4"))
        // Missing warm text is still incomplete for text-only profiles.
        val noWarm = JSONArray(fixture.toString())
        noWarm.getJSONObject(1).put("status", "skipped")
        assertFalse(localAiStageEvidenceComplete(noWarm, "text_lfm3_17b_q4"))
    }

    private fun completeEvidence(profile: String) = JSONArray().apply {
        listOf("text_released_runtime", "text_warm", "photo_released_runtime", "photo_warm", "post_cancel_hello")
            .forEach { put(JSONObject().put("profile", profile).put("case", it).put("status", "complete")) }
        put(JSONObject().put("profile", profile).put("case", "request_cancel")
            .put("status", "cancelled_active_runtime").put("activeBeforeCancel", true).put("activeAfterJoin", 0L))
        put(JSONObject().put("profile", profile).put("case", "simulated_ui_hidden_release")
            .put("status", "released").put("modelMappedBefore", true).put("modelMappedAfter", false)
            .put("activeAfterRelease", 0L))
    }

    @Test fun installedProfilesSyntheticColdWarmCancellationAndRelease() = runBlocking {
        assumeTrue("Explicitly opt in to an exclusive synthetic run",
            InstrumentationRegistry.getArguments().getString("runLocalAiStageBenchmark") == "true")
        @Suppress("DEPRECATION")
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        report.put("appVersionCode", packageInfo.longVersionCode).put("appVersionName", packageInfo.versionName)
            .put("deviceModel", android.os.Build.MODEL).put("sdk", android.os.Build.VERSION.SDK_INT)
        // Do not resume a user's stopped engine or change any model/provider/Fusion choice.
        val prefs = app.getSharedPreferences("circle_custom", 0)
        assumeTrue("Local AI must already be enabled; this test never changes Stop",
            !prefs.getBoolean("local_ai_stopped", false))
        val selectedBefore = prefs.getString("local_ai_model_profile", null)
        val providerBefore = prefs.getString("home_chat_provider", null)
        val fusionBefore = prefs.getBoolean("local_ai_fusion", false)
        val stopPresentBefore = prefs.contains("local_ai_stopped")
        assertEquals("Run with no live local request", 0L, activeRequest.get())
        LocalVisionRuntime.initialize(app)
        assumeTrue("Runtime is stopped; leave the user's preference unchanged", !LocalVisionRuntime.paused.value)
        val requestedProfiles = (InstrumentationRegistry.getArguments().getString("benchmarkProfiles") ?: "${LocalModelCatalog.smallestProfile.id},${LocalModelCatalog.quality.id}")
            .split(',').map(String::trim)
        require(requestedProfiles.size in 1..2 && requestedProfiles.distinct().size == requestedProfiles.size) {
            "Request one or two distinct catalog profiles for this bounded diagnostic."
        }
        report.put("requestedProfiles", JSONArray(requestedProfiles))
        val pairs = requestedProfiles.map(LocalModelCatalog::requireProfile).map { profile ->
            profile to requireNotNull(LocalModelManager.installedModel(app, profile.id)) {
                "Install ${profile.title} explicitly before running; no model is downloaded by this test."
            }
        }
        report.put("models", JSONArray().apply { pairs.forEach { (profile, files) ->
            put(JSONObject().put("profile", profile.id).put("revision", profile.revision)
                .put("modelFile", File(files.modelPath).name).put("modelBytes", File(files.modelPath).length())
                .put("projectorFile", File(files.projectorPath).name).put("projectorBytes", File(files.projectorPath).length()))
        } })
        val image = redSquare()
        val hello = listOf(LocalVisionMessage("user", "Say hello."))
        val photo = listOf(LocalVisionMessage("user", "What color is the large square? Answer briefly.", listOf(image)))
        val started = SystemClock.elapsedRealtime()
        save()
        try {
            withTimeout(runBudgetMillis) {
                for ((profile, files) in pairs) {
                    releaseAndObserve(files)
                    val coldText = generate(profile, files, "text_released_runtime", hello)
                    if (coldText && mapped(files) == true) generate(profile, files, "text_warm", hello)
                    else skipped(profile, "text_warm", "The preceding text load did not leave verifiable model mappings.")
                    releaseAndObserve(files)
                    if (profile.supportsImages) {
                        val coldPhoto = generate(profile, files, "photo_released_runtime", photo)
                        if (coldPhoto && mapped(files) == true) generate(profile, files, "photo_warm", photo)
                        else skipped(profile, "photo_warm", "The preceding photo request did not leave verifiable model mappings.")
                    } else {
                        notApplicable(profile, "photo_released_runtime")
                        notApplicable(profile, "photo_warm")
                    }
                    cancellation(profile, files, if (profile.supportsImages) photo else hello)
                    val recovered = generate(profile, files, "post_cancel_hello", hello)
                    if (recovered && mapped(files) == true) hiddenRelease(profile, files)
                    else skipped(profile, "simulated_ui_hidden_release", "No verifiably loaded model after recovery.")
                    releaseAndObserve(files)
                }
                report.put("status", if (pairs.all { (profile, _) -> requiredMeasurementsComplete(profile.id) })
                    "complete" else "incomplete_diagnostic")
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            report.put("status", "run_budget_exhausted")
        } catch (cancelled: CancellationException) {
            report.put("status", "cancelled"); throw cancelled
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failureClass", failure.javaClass.simpleName)
            throw failure
        } finally {
            // Join child cancellation first through structured concurrency, then request release.
            // The host watchdog is the hard deadline if native cancellation ever stops cooperating.
            withContext(NonCancellable) {
                LocalVisionRuntime.release()
                withTimeoutOrNull(8_000) {
                    while (activeRequest.get() != 0L || pairs.any { mapped(it.second) == true }) delay(50)
                }
            }
            report.put("elapsedMillis", SystemClock.elapsedRealtime() - started)
            report.put("finalActiveRequest", activeRequest.get())
            report.put("finalModelMappings", pairs.any { mapped(it.second) == true })
            val preserved = selectedBefore == prefs.getString("local_ai_model_profile", null) &&
                providerBefore == prefs.getString("home_chat_provider", null) &&
                fusionBefore == prefs.getBoolean("local_ai_fusion", false) &&
                stopPresentBefore == prefs.contains("local_ai_stopped") && !prefs.getBoolean("local_ai_stopped", false)
            report.put("selectionAndStopPreferencesUnchanged", preserved)
            report.put("allRequiredMeasurementsComplete", pairs.all { (profile, _) -> requiredMeasurementsComplete(profile.id) })
            save()
            assertTrue("The benchmark must not change model/provider/Fusion/Stop preferences", preserved)
        }
        assertEquals("A budget-exhausted diagnostic is not a completed run", "complete", report.getString("status"))
        assertEquals(0L, activeRequest.get())
        assertFalse("Model mappings must be released at the end", pairs.any { mapped(it.second) == true })
        assertTrue("Each profile needs cold/warm text/image, observed cancellation, recovery and verified UI-hidden release; inspect JSON for missing evidence",
            report.getBoolean("allRequiredMeasurementsComplete"))
    }

    private suspend fun generate(profile: LocalModelProfile, files: LocalModelFiles, name: String,
                                 messages: List<LocalVisionMessage>): Boolean {
        val first = AtomicLong(-1L)
        val pieces = AtomicInteger()
        val streamed = StringBuffer()
        val system = "You are a helpful offline assistant. Answer briefly."
        val row = JSONObject().put("profile", profile.id).put("case", name)
            .put("pssBeforeKiB", pss()).put("images", messages.sumOf { it.images.size })
        val cpu = Process.getElapsedCpuTime()
        val start = SystemClock.elapsedRealtimeNanos()
        var runtimeEnd = -1L
        var runtimeCpuEnd = -1L
        var complete = false
        try {
            val answer = withTimeout(caseTimeoutMillis) {
                LocalVisionRuntime.generate(files.modelPath, files.projectorPath, system, messages,
                    maxOutputTokens = 16) { piece ->
                    first.compareAndSet(-1L, SystemClock.elapsedRealtimeNanos() - start)
                    pieces.incrementAndGet(); streamed.append(piece)
                }
            }
            runtimeEnd = SystemClock.elapsedRealtimeNanos()
            runtimeCpuEnd = Process.getElapsedCpuTime()
            row.put("status", "complete").put("syntheticAnswer", answer)
                .put("streamMatchesAnswer", answer == streamed.toString())
            assertTrue(answer.isNotBlank())
            assertEquals("Compare raw native pieces with raw return, before guard/envelope handling", answer, streamed.toString())
            val guardStart = SystemClock.elapsedRealtimeNanos()
            try {
                val guarded = AssistantOutputGuard.checked(answer, system)
                row.put("guard", "accepted").put("guardedSyntheticAnswer", guarded)
            } catch (_: Exception) { row.put("guard", "rejected") }
            finally { row.put("guardMillis", (SystemClock.elapsedRealtimeNanos() - guardStart) / 1_000_000.0) }
            complete = true
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive(); row.put("status", "timeout")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { row.put("status", "error").put("errorClass", failure.javaClass.simpleName).put("errorMessage", failure.message?.take(400)) }
        finally {
            if (runtimeEnd < 0) runtimeEnd = SystemClock.elapsedRealtimeNanos()
            if (runtimeCpuEnd < 0) runtimeCpuEnd = Process.getElapsedCpuTime()
            row.put("runtimeTotalMillis", (runtimeEnd - start) / 1_000_000.0)
                .put("firstPieceMillis", if (first.get() < 0) JSONObject.NULL else first.get() / 1_000_000.0)
                .put("streamPieces", pieces.get()).put("processCpuMillis", runtimeCpuEnd - cpu)
                .put("pssAfterKiB", pss()).put("modelMappedAfter", mapped(files) ?: JSONObject.NULL)
            append(row)
        }
        return complete
    }

    private suspend fun cancellation(profile: LocalModelProfile, files: LocalModelFiles,
                                     messages: List<LocalVisionMessage>) = supervisorScope {
        val row = JSONObject().put("profile", profile.id).put("case", "request_cancel")
        val pending = async(Dispatchers.Default) {
            try {
                LocalVisionRuntime.generate(files.modelPath, files.projectorPath,
                    "Answer briefly.", messages, maxOutputTokens = 64) { }
                "complete"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { "error" }
        }
        try {
            withTimeoutOrNull(2_000) { while (activeRequest.get() == 0L && !pending.isCompleted) delay(5) }
            val activeBeforeCancel = activeRequest.get() != 0L && !pending.isCompleted
            val start = SystemClock.elapsedRealtimeNanos()
            withTimeout(5_000) { pending.cancelAndJoin() }
            row.put("status", if (activeBeforeCancel) "cancelled_active_runtime" else "no_active_work_observed")
                .put("activeBeforeCancel", activeBeforeCancel)
                .put("cancelJoinMillis", (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0)
                .put("activeAfterJoin", activeRequest.get())
            assertEquals(0L, activeRequest.get())
        } finally { pending.cancel(); append(row) }
    }

    private suspend fun hiddenRelease(profile: LocalModelProfile, files: LocalModelFiles) {
        val row = JSONObject().put("profile", profile.id).put("case", "simulated_ui_hidden_release")
            .put("modelMappedBefore", mapped(files) ?: JSONObject.NULL).put("pssBeforeKiB", pss())
        val start = SystemClock.elapsedRealtimeNanos()
        instrumentation.runOnMainSync { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
        val released = withTimeoutOrNull(5_000) {
            while (mapped(files) == true || activeRequest.get() != 0L) delay(25)
            mapped(files) == false
        } == true
        row.put("status", if (released) "released" else "unverified_or_timeout")
            .put("elapsedMillis", (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0)
            .put("pssAfterKiB", pss()).put("modelMappedAfter", mapped(files) ?: JSONObject.NULL)
            .put("activeAfterRelease", activeRequest.get())
        append(row)
        // Keep the evidence even when this callback cannot be verified. The final
        // predicate marks the entire diagnostic incomplete, never a passing run.
    }

    private suspend fun releaseAndObserve(files: LocalModelFiles) {
        assertEquals("No user inference may run concurrently with this exclusive diagnostic", 0L, activeRequest.get())
        LocalVisionRuntime.releaseIfIdle()
        withTimeout(5_000) { while (mapped(files) == true) delay(25) }
        assertEquals("/proc mapping observation must be supported for cold/warm claims", false, mapped(files))
    }

    private fun workerPid(): Int? {
        val expected = app.packageName + ":inference"
        for (entry in File("/proc").listFiles() ?: return null) {
            val pid = entry.name.toIntOrNull() ?: continue
            val name = runCatching { File(entry, "cmdline").readText().substringBefore(' ') }.getOrNull() ?: continue
            if (name == expected) return pid
        }
        return null
    }

    // The model is mapped by the private :inference worker process, never this test process.
    private fun mapped(files: LocalModelFiles): Boolean? = runCatching {
        val pid = workerPid() ?: return false
        // Text-only packs have no projector; an empty path must not fail the stat.
        val targets = listOf(files.modelPath, files.projectorPath).filter { it.isNotBlank() }.map { Os.stat(it) }
        // /proc may expose /data/data while Context uses /data/user/0. Even canonicalPath
        // retains that bind-mount alias, so comparing full strings produces a false release.
        val candidates = File("/proc/$pid/maps").useLines { lines ->
            lines.filter { it.contains(".gguf") }.map { it.trim().split(Regex("\\s+"), limit = 6) }.toList()
        }
        var unverified = false
        val found = candidates.any { fields ->
            val inode = fields.getOrNull(4)?.toLongOrNull()
            if (targets.none { it.st_ino == inode }) false
            else {
                val observed = runCatching { Os.stat(fields[5]) }.getOrNull()
                if (observed == null) { unverified = true; false }
                else targets.any { it.st_ino == observed.st_ino && it.st_dev == observed.st_dev }
            }
        }
        if (found) true else if (unverified) null else false
    }.getOrNull()

    // PSS belongs to the :inference worker when it exists; fall back to this process.
    private fun pss(): Int {
        val pid = workerPid()
        if (pid != null) {
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            runCatching { manager.getProcessMemoryInfo(intArrayOf(pid)).firstOrNull()?.totalPss }.getOrNull()?.let { return it }
        }
        return Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss
    }
    private fun requiredMeasurementsComplete(profileId: String): Boolean =
        localAiStageEvidenceComplete(rows, profileId)
    private fun append(row: JSONObject) {
        rows.put(row); save()
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "LOCAL_AI_STAGE $row\n") })
    }
    private fun skipped(profile: LocalModelProfile, name: String, reason: String) =
        append(JSONObject().put("profile", profile.id).put("case", name).put("status", "skipped").put("reason", reason))
    private fun notApplicable(profile: LocalModelProfile, name: String) =
        append(JSONObject().put("profile", profile.id).put("case", name).put("status", "not_applicable")
            .put("reason", "Text-only profile; this pack has no vision projector."))

    private fun save() {
        destination.parentFile?.mkdirs()
        val atomic = AtomicFile(destination)
        val output = atomic.startWrite()
        try { output.write(report.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
    }

    private fun redSquare(): ByteArray {
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawRect(80f, 80f, 432f, 432f, Paint().apply { color = Color.RED })
            }
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }
}

/** Missing, skipped or unverifiable safety stages are not successful measurements. */
internal fun localAiStageEvidenceComplete(rows: JSONArray, profile: String): Boolean {
    val matching = (0 until rows.length()).map { rows.getJSONObject(it) }
        .filter { it.optString("profile") == profile }
    fun row(name: String): JSONObject? = matching.singleOrNull { it.optString("case") == name }
    val vision = row("photo_released_runtime")?.optString("status") != "not_applicable"
    val required = if (vision) listOf("text_released_runtime", "text_warm", "photo_released_runtime", "photo_warm", "post_cancel_hello")
        else listOf("text_released_runtime", "text_warm", "post_cancel_hello")
    if (!required.all { row(it)?.optString("status") == "complete" }) return false
    val cancelled = row("request_cancel") ?: return false
    if (cancelled.optString("status") != "cancelled_active_runtime" ||
        cancelled.opt("activeBeforeCancel") != true || cancelled.optLong("activeAfterJoin", -1L) != 0L) return false
    val released = row("simulated_ui_hidden_release") ?: return false
    return released.optString("status") == "released" && released.opt("modelMappedBefore") == true &&
        released.opt("modelMappedAfter") == false && released.optLong("activeAfterRelease", -1L) == 0L
}
