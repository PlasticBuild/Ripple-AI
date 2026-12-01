package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.os.SystemClock
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Explicit developer benchmark: fixed synthetic prompts measure installed packs on chosen engines.
 * No user chats are read or replayed; the fixed prompt and one generated red square are the only input.
 * Every ordinary admission, heat, memory and policy check still applies, so a refused case is a real
 * device result, not a harness failure. Completed CPU/Vulkan rows also teach the ordinary Automatic
 * timing store with measured samples from this device. The report lists no prompt or answer text.
 */
internal object LocalBenchmarkSuite {
    private const val SYSTEM = "You are a helpful offline assistant. Answer briefly."
    private const val TEXT_PROMPT = "Say hello."
    private const val PHOTO_PROMPT = "What color is the large square? Answer briefly."
    private const val MAX_OUTPUT_TOKENS = 32
    private const val CASE_TIMEOUT_MS = 180_000L
    private const val WARM_RUNS = 2
    private const val SETTLE_MS = 600L
    private const val MAX_ROWS = 96
    private const val WORKER_MEMORY_SAMPLE_MS = 100L

    enum class Status(val wire: String) { COMPLETE("complete"), REFUSED("refused"), ERROR("error"), TIMEOUT("timeout") }

    data class Case(val profileId: String, val backend: RustInferenceWorkerBackend, val photo: Boolean) {
        val label: String get() = "${LocalModelCatalog.requireProfile(profileId).title} · ${backendLabel(backend)}${if (photo) " · photo" else ""}"
    }

    data class Row(val profileId: String, val backend: String, val photo: Boolean, val warm: Boolean,
        val status: String, val totalMillis: Long?, val loadMillis: Long?, val firstTextMillis: Long?,
        val outputTokens: Int?, val pssBeforeKiB: Long?, val pssAfterKiB: Long?,
        val loadedBackend: String?, val message: String?, val workerPeakPssKiB: Long? = null)

    data class Progress(val running: Boolean, val label: String, val done: Int, val total: Int)
    data class Ranking(val profileId: String, val title: String, val backend: String, val tokensPerSecond: Double,
        val workerPeakPssKiB: Long? = null, val tokensPerSecondPerGiB: Double? = null)

    private val progressState = MutableStateFlow(Progress(false, "", 0, 0))
    val progress = progressState.asStateFlow()
    private val reportState = MutableStateFlow<List<Row>?>(null)
    val report = reportState.asStateFlow()

    fun backendLabel(backend: RustInferenceWorkerBackend): String = when (backend) {
        RustInferenceWorkerBackend.CPU -> "CPU"
        RustInferenceWorkerBackend.VULKAN -> "Vulkan"
        RustInferenceWorkerBackend.QUALCOMM_NPU -> "Qualcomm NPU"
        RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON -> "Hexagon NPU"
        RustInferenceWorkerBackend.AUTOMATIC -> "Automatic"
    }

    /** Engines this pack may honestly attempt on this device; refusals are still recorded when run. */
    fun enginesFor(profile: LocalModelProfile): List<RustInferenceWorkerBackend> {
        // Optional text packs without a wire-enum entry still run on the architecture-only CPU path.
        val wire = if (profile.supportsImages) RustInferenceWorkerProfile.forCatalogId(profile.id)
            else runCatching { RustInferenceModelAssets.nativeTextProfile(profile.id) }.getOrNull()
        val engines = mutableListOf<RustInferenceWorkerBackend>()
        if (wire?.supportsRustCpu != false) engines += RustInferenceWorkerBackend.CPU
        if (wire?.supportsVulkan == true) engines += RustInferenceWorkerBackend.VULKAN
        if (DirectHexagonAvailability.available() && DirectNpuPresentation.catalogCompatible(profile))
            engines += RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
        if (GenieXAvailability.enabled && profile.id == RustInferenceNpuPolicy.PROFILE_ID)
            engines += RustInferenceWorkerBackend.QUALCOMM_NPU
        return engines
    }

    fun casesFor(context: Context, backends: Set<RustInferenceWorkerBackend>, includePhotos: Boolean): List<Case> {
        val app = context.applicationContext
        val packs = LocalModelCatalog.profiles.filter { !it.developerOnly &&
            LocalModelManager.installedModel(app, it.id) != null }
        return packs.flatMap { profile ->
            enginesFor(profile).filter { it in backends }.flatMap { backend ->
                val text = Case(profile.id, backend, false)
                if (includePhotos && profile.supportsImages && backend != RustInferenceWorkerBackend.QUALCOMM_NPU)
                    listOf(text, Case(profile.id, backend, true)) else listOf(text)
            }
        }
    }

    private fun pssKiB(): Long = runCatching { Debug.getPss() }.getOrNull()?.toLong() ?: -1L

    private fun redSquareJpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawRect(80f, 80f, 432f, 432f, Paint().apply { color = Color.RED })
            }
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private suspend fun measured(app: Context, profile: LocalModelProfile, files: LocalModelFiles,
        case: Case, warm: Boolean): Row {
        var sample = LocalComputeSample(0L, profile.id, case.backend)
        val workerPid = AtomicReference<Int?>()
        val sink: (LocalComputeSample) -> Unit = {
            sample = it
            it.workerPid?.let(workerPid::set)
        }
        val messages = listOf(LocalVisionMessage("user", if (case.photo) PHOTO_PROMPT else TEXT_PROMPT,
            if (case.photo) listOf(redSquareJpeg()) else emptyList()))
        val before = pssKiB()
        val memory = LocalWorkerMemoryMonitor(app)
        var workerPeakPssKiB: Long? = null
        fun result(status: String, message: String? = null) = Row(profile.id, backendLabel(case.backend),
            case.photo, warm, status, if (status == Status.TIMEOUT.wire) CASE_TIMEOUT_MS else sample.elapsedMs,
            sample.loadMs, sample.firstTextMs, sample.outputTokens,
            before, pssKiB(), if (sample.loaded == RustInferenceLoadedBackend.UNKNOWN) null else sample.loaded.name,
            message, workerPeakPssKiB?.takeIf { it > 0 })
        return try {
            withTimeout(CASE_TIMEOUT_MS) {
                withContext(LocalBenchmarkBackend(case.backend) + LocalComputeTraceScope(sink) +
                    LocalComputeTimingScope.explicitUser(null)) {
                    coroutineScope {
                        val monitorJob = launch {
                            while (true) {
                                memory.sample(workerPid.get())?.let { pss ->
                                    workerPeakPssKiB = maxOf(workerPeakPssKiB ?: 0L, pss)
                                }
                                delay(WORKER_MEMORY_SAMPLE_MS)
                            }
                        }
                        try {
                            LocalVisionRuntime.generate(files.modelPath, files.projectorPath, SYSTEM, messages,
                                maxOutputTokens = MAX_OUTPUT_TOKENS,
                                modelTask = if (case.photo) LocalModelTask.VISION else LocalModelTask.CHAT) { }
                        } finally {
                            monitorJob.cancel()
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            result(Status.COMPLETE.wire)
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            result(Status.TIMEOUT.wire)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            val refused = failure is IllegalArgumentException || failure is IllegalStateException
            result(if (refused) Status.REFUSED.wire else Status.ERROR.wire, failure.message?.take(200))
        }
    }

    /** Rows from complete requested cases carry forward; partial or stale cases are re-measured. */
    internal fun resumePlan(cases: List<Case>, prior: List<Row>): Pair<List<Row>, List<Case>> {
        fun Row.key() = Triple(profileId, backend, photo)
        fun Case.key() = Triple(profileId, backendLabel(backend), photo)
        val wanted = cases.map { it.key() }
        val complete = prior.filter { it.key() in wanted }
            .groupBy { it.key() }
            .filterValues { it.size >= WARM_RUNS + 1 }
        return wanted.flatMap { complete[it].orEmpty() } to cases.filter { it.key() !in complete.keys }
    }

    suspend fun run(context: Context, cases: List<Case>, resume: Boolean = false): List<Row> = withContext(Dispatchers.IO) {
        require(cases.isNotEmpty() && cases.size <= MAX_ROWS / 2) { "Choose at least one model and engine." }
        val app = context.applicationContext
        val (carried, todo) = if (resume) resumePlan(cases, loadPersisted(app).orEmpty())
            else Pair(emptyList(), cases)
        val rows = ArrayList(carried)
        if (todo.isEmpty()) {
            reportState.value = rows.toList()
            return@withContext rows
        }
        LocalVisionRuntime.benchmarkExclusive(app) {
            try {
                todo.forEach { case ->
                    currentCoroutineContext().ensureActive()
                    val profile = LocalModelCatalog.requireProfile(case.profileId)
                    val files = LocalModelManager.installedModel(app, case.profileId)
                        ?: error("Install ${profile.title} before benchmarking it.")
                    progressState.value = Progress(true, case.label, rows.size,
                        carried.size + todo.size * (WARM_RUNS + 1))
                    LocalVisionRuntime.release()
                    var waited = 0L
                    while (LocalVisionRuntime.benchmarkActiveRequestId != 0L && waited < 10_000L) {
                        delay(50); waited += 50
                    }
                    delay(SETTLE_MS)
                    rows += measured(app, profile, files, case, warm = false)
                    persist(app, rows)
                    repeat(WARM_RUNS) {
                        currentCoroutineContext().ensureActive()
                        rows += measured(app, profile, files, case, warm = true)
                        persist(app, rows)
                    }
                }
            } finally {
                progressState.value = Progress(false, "", rows.size, rows.size)
                reportState.value = rows.toList()
                persist(app, rows)
                LocalVisionRuntime.release()
            }
        }
        rows
    }

    /** Warm completed rows ranked by measured decode speed; the primary device pecking evidence. */
    fun ranking(rows: List<Row>): List<Ranking> = rows
        .filter { it.warm && it.status == Status.COMPLETE.wire && (it.outputTokens ?: 0) > 1 && (it.totalMillis ?: 0) > 0 }
        .groupBy { it.profileId to it.backend }
        .mapNotNull { (key, group) ->
            val best = group.minByOrNull { it.totalMillis!! } ?: return@mapNotNull null
            val seconds = best.totalMillis!! / 1000.0
            if (seconds <= 0) return@mapNotNull null
            val speed = best.outputTokens!! / seconds
            val peak = group.mapNotNull { it.workerPeakPssKiB }.filter { it > 0 }.maxOrNull()
            Ranking(key.first, LocalModelCatalog.requireProfile(key.first).title, key.second, speed,
                peak, peak?.let { speed * 1024.0 * 1024.0 / it })
        }
        .sortedWith(compareBy({ it.profileId }, { -it.tokensPerSecond }))

    /** One row per pack: the fastest engine measured on this device. */
    fun bestEnginePerPack(rows: List<Row>): List<Ranking> = ranking(rows)
        .groupBy { it.profileId }.values.map { group -> group.maxByOrNull { it.tokensPerSecond }!! }
        .sortedByDescending { it.tokensPerSecond }

    /** Missing worker PSS is excluded; this is not a battery or model-quality score. */
    fun efficiencyPerPack(rows: List<Row>): List<Ranking> = ranking(rows)
        .filter { it.tokensPerSecondPerGiB != null }
        .groupBy { it.profileId }.values.map { group -> group.maxByOrNull { it.tokensPerSecondPerGiB!! }!! }
        .sortedByDescending { it.tokensPerSecondPerGiB }

    /** Same-device text fallback order: throughput first, sampled memory efficiency as tie-breaker. */
    fun performanceOrder(rows: List<Row>): List<String> = bestEnginePerPack(rows.filter { row ->
        !row.photo && LocalModelCatalog.profiles.any { profile -> profile.id == row.profileId }
    })
        .sortedWith(compareByDescending<Ranking> { it.tokensPerSecond }
            .thenByDescending { it.tokensPerSecondPerGiB ?: -1.0 })
        .map { it.profileId }

    /** SOC_MODEL is unavailable before API 31; older devices retain capacity-based fallback. */
    private fun currentDeviceSoc(): String? = if (android.os.Build.VERSION.SDK_INT >= 31)
        android.os.Build.SOC_MODEL else null

    /** Never route from a report copied from another device; incomplete rows are excluded by ranking. */
    fun performanceOrder(context: Context): List<String> {
        val target = file(context.applicationContext)
        if (!target.isFile || target.length() > 1024 * 1024) return emptyList()
        val metadata = runCatching { JSONObject(target.readText()) }.getOrNull() ?: return emptyList()
        val model = metadata.optString("deviceModel")
        val soc = metadata.optString("soc")
        if (model.isBlank() || soc.isBlank() || model != android.os.Build.MODEL || soc != currentDeviceSoc())
            return emptyList()
        return runCatching { performanceOrder(parseRows(metadata).also { reportState.value = it }) }
            .getOrDefault(emptyList())
    }

    private fun file(app: Context) = File(app.filesDir, "validation/local-model-benchmark.json")

    fun loadPersisted(context: Context): List<Row>? {
        val target = file(context.applicationContext)
        if (!target.isFile || target.length() > 1024 * 1024) return null
        return runCatching { parseRows(JSONObject(target.readText())).also { reportState.value = it } }.getOrNull()
    }

    private fun parseRows(report: JSONObject): List<Row> {
        val rows = report.getJSONArray("rows")
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            Row(row.getString("profileId"), row.getString("backend"), row.getBoolean("photo"),
                row.getBoolean("warm"), row.getString("status"),
                row.optLong("totalMillis", -1).takeIf { it >= 0 }, row.optLong("loadMillis", -1).takeIf { it >= 0 },
                row.optLong("firstTextMillis", -1).takeIf { it >= 0 },
                row.optInt("outputTokens", -1).takeIf { it >= 0 },
                row.optLong("pssBeforeKiB", -1).takeIf { it >= 0 }, row.optLong("pssAfterKiB", -1).takeIf { it >= 0 },
                row.optString("loadedBackend").takeIf { it.isNotEmpty() },
                row.optString("message").takeIf { it.isNotEmpty() },
                row.optLong("workerPeakPssKiB", -1).takeIf { it >= 0 })
        }
    }

    private fun persist(app: Context, rows: List<Row>) {
        runCatching {
            val json = JSONObject()
                .put("schema", 2)
                .put("syntheticOnly", true)
                .put("deviceModel", android.os.Build.MODEL)
                .put("soc", currentDeviceSoc().orEmpty())
                .put("recordedAtEpochMs", System.currentTimeMillis())
                .put("rows", JSONArray().apply {
                    rows.takeLast(MAX_ROWS).forEach { row ->
                        put(JSONObject()
                            .put("profileId", row.profileId).put("backend", row.backend)
                            .put("photo", row.photo).put("warm", row.warm).put("status", row.status)
                            .put("totalMillis", row.totalMillis ?: -1).put("loadMillis", row.loadMillis ?: -1)
                            .put("firstTextMillis", row.firstTextMillis ?: -1)
                            .put("outputTokens", row.outputTokens ?: -1)
                            .put("pssBeforeKiB", row.pssBeforeKiB ?: -1).put("pssAfterKiB", row.pssAfterKiB ?: -1)
                            .put("loadedBackend", row.loadedBackend ?: "").put("message", row.message ?: "")
                            .put("workerPeakPssKiB", row.workerPeakPssKiB ?: -1))
                    }
                })
            val target = file(app)
            check(target.parentFile?.isDirectory == true || target.parentFile?.mkdirs() == true)
            val atomic = AtomicFile(target)
            val output = atomic.startWrite()
            try {
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                atomic.finishWrite(output)
            } catch (failure: Throwable) {
                atomic.failWrite(output); throw failure
            }
        }
    }
}
