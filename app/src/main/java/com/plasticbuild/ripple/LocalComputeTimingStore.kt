package com.plasticbuild.ripple

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/** App-private, non-backed-up, bounded metadata. Missing/corrupt evidence always means CPU. */
internal object LocalComputeTimingStore {
    private const val MAX_FILE_BYTES = 64 * 1024
    private val lock = Any()
    private var apkStamp: String? = null
    private var apkSha: String? = null
    data class Request(val identity: String, val shape: String) {
        fun key(warm: Boolean) = digest("$identity|$shape|warm=$warm")
    }

    /** Only exact verified managed packs can teach Automatic. Imports keep the conservative default. */
    fun request(context: Context, model: RustInferenceWorkerModel, inputBytes: Long,
        imagePixels: List<Long>, maxOutputTokens: Int): Request? = try {
        if (!eligible(model)) null else {
            val pack = LocalModelCatalog.profiles.singleOrNull { profile ->
                val files = LocalModelManager.installedModel(context, profile.id)
                files != null && files.modelPath == model.model && files.projectorPath == model.projector
            }
            pack?.let {
                val app = context.applicationInfo
                val apks = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map(::File).sortedBy { it.canonicalPath }
                val stamp = apks.joinToString("|") { apk -> "${apk.canonicalPath}|${apk.length()}|${apk.lastModified()}" }
                val runtime = synchronized(lock) {
                    if (apkStamp != stamp) {
                        apkSha = digest(apks.joinToString("|") { apk -> shaFile(apk) })
                        apkStamp = stamp
                    }
                    requireNotNull(apkSha)
                }
                val identity = identity(context.packageName, runtime,
                    listOf(Build.FINGERPRINT, Build.HARDWARE, Build.BOARD, Build.VERSION.SDK_INT.toString()),
                    model.profile.id, model.cache.nativeId, pack.revision,
                    pack.files.map { file -> "${file.name}:${file.size}:${file.sha256}" })
                Request(identity, LocalComputeTimingPolicy.shape(inputBytes, imagePixels, maxOutputTokens))
            }
        }
    } catch (_: Exception) { null }

    fun eligible(model: RustInferenceWorkerModel) = model.profile.supportsVulkan

    internal fun identity(packageName: String, runtime: String, device: List<String>, profile: String,
        cache: String, revision: String, filePins: List<String>): String = digest(
        (listOf(packageName, runtime) + device + listOf(profile, cache, revision) + filePins)
            .joinToString("") { "${it.length}:$it" })

    fun choose(context: Context, request: Request?, cpuWarm: Boolean, vulkanWarm: Boolean,
        nowMs: Long = System.currentTimeMillis()): RustInferenceWorkerBackend = synchronized(lock) {
        if (request == null) RustInferenceWorkerBackend.CPU else {
            val rows = load(context)
            LocalComputeTimingPolicy.choose(rows[request.key(cpuWarm)].orEmpty(),
                rows[request.key(vulkanWarm)].orEmpty(), nowMs)
        }
    }

    /** Immutable real cold CPU baseline only; this neither records nor selects a winner. */
    fun coldCpuBaseline(context: Context, request: Request, nowMs: Long = System.currentTimeMillis()): List<LocalComputeTimingPolicy.Sample> =
        synchronized(lock) {
            load(context)[request.key(false)].orEmpty().filter {
                it.backend == RustInferenceWorkerBackend.CPU && LocalComputeTimingPolicy.fresh(it, nowMs)
            }.takeLast(3).takeIf { rows -> rows.size == 3 && rows.all { it.outcome == LocalComputeTimingPolicy.Outcome.SUCCESS } &&
                rows.maxOf { it.durationMs } <= rows.minOf { it.durationMs } * 2L }?.toList().orEmpty()
        }

    fun record(context: Context, request: Request?, warm: Boolean, sample: LocalComputeTimingPolicy.Sample,
        nowMs: Long = System.currentTimeMillis()) {
        if (request == null || sample.outcome == LocalComputeTimingPolicy.Outcome.CANCELLED) return
        synchronized(lock) {
            try {
                val rows = load(context)
                // A backend failure survives loss of residency. Successful timing remains warmth-specific.
                // Cold then warm is deterministic, and both barriers commit in one atomic file update.
                val keys = if (sample.outcome == LocalComputeTimingPolicy.Outcome.FAILURE)
                    listOf(request.key(false), request.key(true)) else listOf(request.key(warm))
                keys.forEach { key -> rows[key] = LocalComputeTimingPolicy.append(rows[key].orEmpty(), sample, nowMs) }
                rows.entries.removeAll { it.value.none { row -> LocalComputeTimingPolicy.fresh(row, nowMs) } }
                while (rows.size > LocalComputeTimingPolicy.MAX_KEYS) rows.remove(rows.keys.first())
                val bytes = encode(rows)
                require(bytes.size <= MAX_FILE_BYTES)
                val file = file(context)
                check(file.baseFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                val stream = file.startWrite()
                try { stream.write(bytes); file.finishWrite(stream) }
                catch (failure: Exception) { file.failWrite(stream); throw failure }
            } catch (_: Exception) { /* Timing metadata cannot break or retry a user's request. */ }
        }
    }

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "local-compute/request-timings-v1.bin"))
    private fun load(context: Context): LinkedHashMap<String, List<LocalComputeTimingPolicy.Sample>> = try {
        file(context).openRead().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_FILE_BYTES + 1 - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
                require(output.size() <= MAX_FILE_BYTES)
            }
            val bytes = output.toByteArray()
            require(bytes.size <= MAX_FILE_BYTES)
            decode(bytes)
        }
    } catch (_: Exception) { linkedMapOf() }

    internal fun encode(rows: Map<String, List<LocalComputeTimingPolicy.Sample>>): ByteArray {
        require(rows.size <= LocalComputeTimingPolicy.MAX_KEYS)
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.writeInt(1); data.writeInt(rows.size)
            rows.forEach { (key, samples) ->
                require(key.matches(Regex("[0-9a-f]{64}")) && samples.size <= LocalComputeTimingPolicy.MAX_PER_BACKEND * 2)
                data.writeUTF(key); data.writeInt(samples.size)
                samples.forEach { row ->
                    require(row.backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN) &&
                        row.outcome != LocalComputeTimingPolicy.Outcome.CANCELLED)
                    data.writeInt(row.backend.wireId); data.writeLong(row.durationMs); data.writeLong(row.atMs)
                    data.writeInt(row.outcome.ordinal); data.writeInt(row.promptTokens); data.writeInt(row.outputTokens)
                }
            }
        }
        return output.toByteArray()
    }

    internal fun decode(bytes: ByteArray): LinkedHashMap<String, List<LocalComputeTimingPolicy.Sample>> {
        require(bytes.size <= MAX_FILE_BYTES)
        val rows = linkedMapOf<String, List<LocalComputeTimingPolicy.Sample>>()
        DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            require(data.readInt() == 1)
            val count = data.readInt(); require(count in 0..LocalComputeTimingPolicy.MAX_KEYS)
            repeat(count) {
                val key = data.readUTF(); require(key.matches(Regex("[0-9a-f]{64}")) && key !in rows)
                val size = data.readInt(); require(size in 0..LocalComputeTimingPolicy.MAX_PER_BACKEND * 2)
                rows[key] = List(size) {
                    val backend = data.readInt().let { value -> RustInferenceWorkerBackend.entries.single { it.wireId == value } }
                    val duration = data.readLong(); val at = data.readLong()
                    val outcome = data.readInt().let { value -> LocalComputeTimingPolicy.Outcome.entries[value] }
                    val prompt = data.readInt(); val output = data.readInt()
                    LocalComputeTimingPolicy.Sample(backend, duration, at, outcome, prompt, output).also { row ->
                        require(LocalComputeTimingPolicy.fresh(row, at))
                    }
                }
            }
            require(data.read() == -1)
        }
        return rows
    }

    private fun shaFile(file: File): String {
        val before = "${file.length()}:${file.lastModified()}"
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(1024 * 1024)
            while (true) { val count = input.read(bytes); if (count < 0) break; hash.update(bytes, 0, count) }
        }
        check(before == "${file.length()}:${file.lastModified()}")
        return hex(hash.digest())
    }
    private fun digest(value: String) = hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
