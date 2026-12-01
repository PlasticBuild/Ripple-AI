package com.plasticbuild.ripple

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import java.io.*
import java.security.MessageDigest

/** Explicit synthetic comparisons only. Passive/user/Ghost requests never write this file. */
internal object DirectAutomaticEvidence {
    private const val MAX_BYTES = 64 * 1024
    private const val MAX_KEYS = 32
    private val lock = Any()
    private val revoked = linkedSetOf<String>() // Fail closed in this process even if an atomic write fails.
    private fun revoke(key: String) { revoked.add(key); while (revoked.size > MAX_KEYS) revoked.remove(revoked.first()) }
    private var apkStamp = ""
    private var apkPin = ""
    data class Request(val key: String) { init { require(key.matches(Regex("[a-f0-9]{64}"))) } }
    data class Cohorts(val cpuCold: List<LocalComputeTimingPolicy.Sample>, val cpuWarm: List<LocalComputeTimingPolicy.Sample>,
        val directCold: List<LocalComputeTimingPolicy.Sample>, val directWarm: List<LocalComputeTimingPolicy.Sample>) {
        fun lists() = listOf(cpuCold, cpuWarm, directCold, directWarm)
    }
    /** All concrete runtime/shape choices are captured before dispatch; no request content/hash. */
    fun request(context: Context, model: RustInferenceWorkerModel, inputBytes: Long, pixels: List<Long>,
        maxOutput: Int, sampler: RustInferenceWorkerSampler = RustInferenceWorkerSampler(), thinking: Boolean = false): Request? = try {
        if (!BuildConfig.DIRECT_HEXAGON_ENABLED || Build.VERSION.SDK_INT < 31 || !DirectHexagonRuntimePack.supportedDevice() ||
            model.cache != RustInferenceWorkerCache.DENSE || !eligibleOutputBudget(model.profile, maxOutput) || thinking) null
        else {
            val direct = model.copy(backend = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
            val pack = DirectHexagonPolicy.catalog(direct)
            require(LocalModelManager.installedModel(context, pack.id) == LocalModelFiles(model.model, model.projector))
            val identity = listOf("explicit-synthetic-v2", context.packageName, apk(context), Build.FINGERPRINT, Build.SOC_MODEL,
                DirectHexagonRuntimePack.MANIFEST_SHA, DirectHexagonPolicy.RESULT_CONTRACT,
                pack.id, pack.revision, model.model, model.projector, model.cache.name,
                LocalReplyTokenBudget.contextTokens(model.profile, RustInferenceWorkerBackend.CPU).toString(),
                DirectHexagonPolicy.context(model.profile).toString(), DirectHexagonPolicy.visionBackend(model.profile, model.projector.isNotEmpty()),
                DirectHexagonPolicy.templateMode(model.profile), sampler.toString(), "thinking=false") +
                pack.files.map { "${it.name}:${it.size}:${it.sha256}" } +
                (if (pack.id == DirectOrcaPreparation.PROFILE) listOf(DirectOrcaProtocol.PINS.derived.toString()) else emptyList()) +
                LocalComputeTimingPolicy.shape(inputBytes, pixels, maxOutput)
            Request(identityKey(identity))
        }
    } catch (_: Exception) { null }

    // Keep the synthetic comparison cohort fixed for other models. Exact managed Bonsai
    // uses a separate shape for its actual output budget and still passes Direct admission.
    internal fun eligibleOutputBudget(profile: RustInferenceWorkerProfile, maxOutput: Int): Boolean =
        maxOutput == LocalVisionRuntime.DEFAULT_OUTPUT_TOKENS ||
            (profile == RustInferenceWorkerProfile.BONSAI2_4B && maxOutput in 2..1024)

    /** Metadata resolution only; exact actual-shape selection and LOAD admission stay in Runtime. */
    fun hasCurrentWinner(context: Context, profile: LocalModelProfile, files: LocalModelFiles, photo: Boolean): Boolean {
        if (photo && !profile.supportsImages) return false
        val wire = if (profile.supportsImages) RustInferenceWorkerProfile.forCatalogId(profile.id)
            else RustInferenceModelAssets.nativeTextProfile(profile.id)
        val model = RustInferenceWorkerModel(wire, files.modelPath, files.projectorPath,
            File(files.modelPath).parent.orEmpty(), RustInferenceWorkerBackend.AUTOMATIC)
        val messages = listOf(LocalVisionMessage("user", DirectAutomaticSyntheticAnswer.question(photo)))
        val key = request(context, model, LocalReplyTokenBudget.textPromptUpperBound(DirectAutomaticSyntheticAnswer.SYSTEM, messages),
            if (photo) listOf(768L * 768L) else emptyList(), LocalVisionRuntime.DEFAULT_OUTPUT_TOKENS) ?: return false
        return listOf(false to false, false to true, true to false, true to true).any { (cpu, direct) ->
            choose(context, key, cpu, direct) == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
        }
    }
    internal fun mayDeferManual(routing: Boolean, backend: RustInferenceWorkerBackend, directEnabled: Boolean, hasWinner: Boolean) =
        !routing && directEnabled && backend == RustInferenceWorkerBackend.AUTOMATIC && hasWinner

    internal fun identityKey(parts: List<String>): String = digest(parts.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
    private fun apk(context: Context): String = synchronized(lock) {
        val paths = (listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()).map(::File).sortedBy { it.canonicalPath }
        val stamp = paths.joinToString("|") { "${it.canonicalPath}:${it.length()}:${it.lastModified()}" }
        if (stamp != apkStamp) {
            apkPin = identityKey(paths.map { file ->
                val before = "${file.length()}:${file.lastModified()}"; val hash = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input -> val bytes = ByteArray(1024 * 1024); try { while (true) {
                    val n = input.read(bytes); if (n < 0) break; hash.update(bytes, 0, n)
                } } finally { bytes.fill(0) } }
                check(before == "${file.length()}:${file.lastModified()}"); hex(hash.digest())
            }); apkStamp = stamp
        }
        apkPin
    }
    fun choose(context: Context, request: Request?, cpuWarm: Boolean, directWarm: Boolean, now: Long = System.currentTimeMillis()): RustInferenceWorkerBackend = synchronized(lock) {
        if (request == null || request.key in revoked) return@synchronized RustInferenceWorkerBackend.CPU
        val rows = load(context)[request.key] ?: return@synchronized RustInferenceWorkerBackend.CPU
        winner(rows, cpuWarm, directWarm, now)
    }

    /**
     * Qualified exact-pack defaults apply to a new evidence shape, while any existing incomplete,
     * stale or failed evidence remains a CPU decision. This keeps selected-text/OCR prompts from
     * losing the managed Bonsai Hexagon path just because their prompt bucket has no benchmark yet.
     */
    fun chooseOrDefault(context: Context, request: Request?, cpuWarm: Boolean, directWarm: Boolean,
        candidateDefault: RustInferenceWorkerBackend, now: Long = System.currentTimeMillis()): RustInferenceWorkerBackend {
        require(candidateDefault == RustInferenceWorkerBackend.CPU ||
            candidateDefault == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        if (candidateDefault == RustInferenceWorkerBackend.CPU) return choose(context, request, cpuWarm, directWarm, now)
        return synchronized(lock) {
            if (request == null || request.key in revoked) return@synchronized RustInferenceWorkerBackend.CPU
            // An unreadable/oversized store is not a new bucket: fail closed instead of
            // granting the qualified default merely because rows could not be proven.
            val values = loadOrNull(context) ?: return@synchronized RustInferenceWorkerBackend.CPU
            chooseRowsOrDefault(values[request.key], cpuWarm, directWarm, candidateDefault, now)
        }
    }
    internal fun chooseRowsOrDefault(rows: Cohorts?, cpuWarm: Boolean, directWarm: Boolean,
        candidateDefault: RustInferenceWorkerBackend, now: Long): RustInferenceWorkerBackend {
        require(candidateDefault == RustInferenceWorkerBackend.CPU ||
            candidateDefault == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        if (candidateDefault == RustInferenceWorkerBackend.CPU) return rows?.let { winner(it, cpuWarm, directWarm, now) }
            ?: RustInferenceWorkerBackend.CPU
        if (rows == null) return candidateDefault
        return if (!LocalComputeTimingPolicy.directBenchmarkReady(rows.cpuCold, rows.cpuWarm, rows.directCold, rows.directWarm, now))
            RustInferenceWorkerBackend.CPU else winner(rows, cpuWarm, directWarm, now)
    }
    internal fun winner(rows: Cohorts, cpuWarm: Boolean, directWarm: Boolean, now: Long): RustInferenceWorkerBackend =
        if (!LocalComputeTimingPolicy.directBenchmarkReady(rows.cpuCold, rows.cpuWarm, rows.directCold, rows.directWarm, now)) RustInferenceWorkerBackend.CPU
        else LocalComputeTimingPolicy.choose(if (cpuWarm) rows.cpuWarm else rows.cpuCold,
            if (directWarm) rows.directWarm else rows.directCold, now, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)

    /** Revoke a learned choice after a real failure. No user sample or prompt-derived data is added. */
    fun invalidate(context: Context, request: Request?) {
        if (request == null) return
        synchronized(lock) {
            revoke(request.key)
            try { val rows = load(context); if (rows.remove(request.key) != null) save(context, rows) }
            catch (_: Exception) { try { file(context).delete() } catch (_: Exception) { } }
        }
    }

    /** Only the explicit fixed-case collector calls publish, after all workers have retired. */
    fun publish(context: Context, request: Request, rows: Cohorts, now: Long = System.currentTimeMillis()) = synchronized(lock) {
        require(LocalComputeTimingPolicy.directBenchmarkReady(rows.cpuCold, rows.cpuWarm, rows.directCold, rows.directWarm, now))
        val values = load(context)
        // A new comparison is not a refund of a recent failed backend.
        val old = values[request.key]
        fun merge(previous: List<LocalComputeTimingPolicy.Sample>, fresh: List<LocalComputeTimingPolicy.Sample>) =
            previous.filter { it.outcome == LocalComputeTimingPolicy.Outcome.FAILURE &&
                LocalComputeTimingPolicy.fresh(it, now, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) }.takeLast(5) + fresh.takeLast(3)
        values[request.key] = if (old == null) rows else Cohorts(merge(old.cpuCold, rows.cpuCold),
            merge(old.cpuWarm, rows.cpuWarm), merge(old.directCold, rows.directCold), merge(old.directWarm, rows.directWarm))
        while (values.size > MAX_KEYS) values.remove(values.keys.first())
        save(context, values)
        val combined = checkNotNull(values[request.key])
        if (LocalComputeTimingPolicy.directBenchmarkReady(combined.cpuCold, combined.cpuWarm, combined.directCold, combined.directWarm, now))
            revoked.remove(request.key)
        Unit
    }
    /** A failed explicit native run invalidates a previous result; Stop is never a failure sample. */
    fun failed(context: Context, request: Request, sample: LocalComputeTimingPolicy.Sample) = synchronized(lock) {
        require(sample.outcome == LocalComputeTimingPolicy.Outcome.FAILURE &&
            LocalComputeTimingPolicy.fresh(sample, sample.atMs, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
        revoke(request.key)
        val values = load(context); val old = values[request.key] ?: Cohorts(emptyList(), emptyList(), emptyList(), emptyList())
        fun plus(rows: List<LocalComputeTimingPolicy.Sample>) = (rows + sample).takeLast(8)
        values[request.key] = if (sample.backend == RustInferenceWorkerBackend.CPU)
            old.copy(cpuCold = plus(old.cpuCold), cpuWarm = plus(old.cpuWarm)) else old.copy(directCold = plus(old.directCold), directWarm = plus(old.directWarm))
        while (values.size > MAX_KEYS) values.remove(values.keys.first())
        save(context, values)
    }
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "local-compute/explicit-direct-v2.bin"))
    private fun save(context: Context, rows: Map<String, Cohorts>) {
        val bytes = encode(rows); val file = file(context); check(file.baseFile.parentFile!!.let { it.isDirectory || it.mkdirs() })
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch (e: Exception) { file.failWrite(output); throw e }
    }
    private fun load(context: Context): LinkedHashMap<String, Cohorts> = loadOrNull(context) ?: linkedMapOf()
    private fun loadOrNull(context: Context): LinkedHashMap<String, Cohorts>? {
        val stored = file(context)
        // Missing is a valid empty store; unreadable, oversized or malformed evidence is not.
        if (!stored.baseFile.isFile) return linkedMapOf()
        return try {
            stored.openRead().use { input ->
                val bytes = input.readBytesBounded(MAX_BYTES); decode(bytes)
            }
        } catch (_: Exception) { null }
    }
    private fun InputStream.readBytesBounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream(); val buffer = ByteArray(4096)
        while (true) { val n = read(buffer, 0, minOf(buffer.size, limit + 1 - out.size())); if (n < 0) break
            out.write(buffer, 0, n); require(out.size() <= limit) }
        return out.toByteArray()
    }
    internal fun encode(rows: Map<String, Cohorts>): ByteArray {
        require(rows.size <= MAX_KEYS)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(2); data.writeInt(rows.size)
            rows.forEach { (key, cohorts) ->
                require(key.matches(Regex("[a-f0-9]{64}"))); data.writeUTF(key)
                cohorts.lists().forEachIndexed { index, samples ->
                    require(samples.size <= 8); data.writeInt(samples.size)
                    samples.forEach { row ->
                        require(row.backend == if (index < 2) RustInferenceWorkerBackend.CPU else RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                        require(LocalComputeTimingPolicy.fresh(row, row.atMs, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
                        data.writeLong(row.durationMs); data.writeLong(row.atMs); data.writeInt(row.outcome.ordinal)
                        data.writeInt(row.promptTokens); data.writeInt(row.outputTokens)
                    }
                }
            }
        }
        return out.toByteArray().also { require(it.size <= MAX_BYTES) }
    }
    internal fun decode(bytes: ByteArray): LinkedHashMap<String, Cohorts> {
        require(bytes.size <= MAX_BYTES); val rows = linkedMapOf<String, Cohorts>()
        DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            require(data.readInt() == 2); val count = data.readInt(); require(count in 0..MAX_KEYS)
            repeat(count) {
                val key = data.readUTF(); require(key.matches(Regex("[a-f0-9]{64}")) && key !in rows)
                val lists = List(4) { index ->
                    val size = data.readInt(); require(size in 0..8)
                    List(size) { LocalComputeTimingPolicy.Sample(if (index < 2) RustInferenceWorkerBackend.CPU else RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON,
                        data.readLong(), data.readLong(), LocalComputeTimingPolicy.Outcome.entries[data.readInt()], data.readInt(), data.readInt()).also {
                        require(LocalComputeTimingPolicy.fresh(it, it.atMs, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
                    } }
                }; rows[key] = Cohorts(lists[0], lists[1], lists[2], lists[3])
            }; require(data.read() == -1)
        }; return rows
    }
    private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
