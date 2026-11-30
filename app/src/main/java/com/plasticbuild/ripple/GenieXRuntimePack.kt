package com.plasticbuild.ripple

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

internal data class GenieXPackEntry(val name: String, val bytes: Long, val sha256: String)
internal data class GenieXPackSpec(val entries: List<GenieXPackEntry>) {
    val expandedBytes get() = entries.sumOf { it.bytes }
    companion object {
        fun parse(json: JSONObject): GenieXPackSpec {
            require(json.keys().asSequence().toSet() == setOf("schema", "version", "abi", "downloadUrl", "archiveBytes", "archiveSha256", "entries"))
            require(json.getInt("schema") == 1 && json.getString("version") == GenieXRuntimePack.VERSION &&
                json.getString("abi") == "arm64-v8a" && json.getString("downloadUrl") == GenieXRuntimePack.URL &&
                json.getLong("archiveBytes") == GenieXRuntimePack.ARCHIVE_BYTES && json.getString("archiveSha256") == GenieXRuntimePack.ARCHIVE_SHA)
            val rows = json.getJSONArray("entries")
            require(rows.length() == 51)
            val entries = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                require(row.keys().asSequence().toSet() == setOf("name", "bytes", "sha256"))
                GenieXPackEntry(row.getString("name"), row.getLong("bytes"), row.getString("sha256")).also {
                    require(it.name.matches(Regex("lib[A-Za-z0-9_+.-]+\\.so")) && ".." !in it.name &&
                        it.bytes in 1..100L * 1024 * 1024 && it.sha256.matches(Regex("[a-f0-9]{64}")))
                }
            }
            require(entries.map { it.name } == entries.map { it.name }.distinct().sorted())
            require(entries.sumOf { it.bytes } == 217_300_164L)
            return GenieXPackSpec(entries)
        }
    }
}

/** The worker keeps this shared lease until process death, including gaps between requests. */
internal class GenieXVerifiedRuntimePack internal constructor(
    val directory: String, val manifestSha256: String, private val file: RandomAccessFile, private val lock: FileLock,
) : Closeable {
    override fun close() { try { lock.release() } finally { file.close() } }
}

/** Official optional binaries; no model, request, image, chat or user data is downloaded or uploaded. */
internal object GenieXRuntimePack {
    const val VERSION = "0.8.0"
    const val ARCHIVE_BYTES = 82_167_359L
    const val ARCHIVE_SHA = "330d4d20ca27b449ba3e1b588fa2e964124e1682c01502952b483875d902dcc9"
    const val MANIFEST_SHA = "b9e0397bb968c8961441523634b33e19933286527980a4accacd2db27bbbd204"
    const val URL = "https://github.com/qualcomm/GenieX/releases/download/v0.8.0/geniex-android-aar-v0.8.0.aar"
    private const val ASSET = "local-backends/geniex-runtime.json"
    private val installMutex = kotlinx.coroutines.sync.Mutex()

    fun supportedDevice(): Boolean = Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL == "SM8750" &&
        Build.SUPPORTED_ABIS.contains("arm64-v8a")

    private fun digest(file: File): String = file.inputStream().buffered().use { input ->
        val hash = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(1024 * 1024)
        while (true) { val count = input.read(bytes); if (count < 0) break; hash.update(bytes, 0, count) }
        hash.digest().joinToString("") { "%02x".format(it) }
    }
    private fun spec(context: Context): GenieXPackSpec {
        val raw = context.assets.open(ASSET).use { it.readBytes() }
        require(raw.size == 6582 && MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) } == MANIFEST_SHA)
        return GenieXPackSpec.parse(JSONObject(raw.toString(Charsets.US_ASCII)))
    }
    private fun ordinary(file: File): File = file.absoluteFile.also {
        require(it.canonicalFile == it) { "NPU storage must be an ordinary private directory." }
    }
    private fun root(context: Context): File {
        // Android may expose its trusted app root through /data/user/0 -> /data/data.
        // Resolve that platform-owned alias once; every child remains strictly canonical.
        val base = ordinary(context.applicationContext.noBackupFilesDir.canonicalFile)
        return ordinary(File(base, "local-backends/geniex/$VERSION/$MANIFEST_SHA"))
    }
    private fun directory(root: File) = ordinary(File(root, "arm64-v8a"))
    private fun lock(root: File, shared: Boolean): Pair<RandomAccessFile, FileLock> {
        require(root.isDirectory || root.mkdirs())
        ordinary(root)
        val file = RandomAccessFile(ordinary(File(root, "pack.lock")), "rw")
        val held = try { file.channel.tryLock(0, Long.MAX_VALUE, shared) } catch (_: Exception) { null }
        if (held == null) { file.close(); throw IOException("Stop local AI before changing its NPU runtime.") }
        return file to held
    }
    private fun inventory(folder: File, spec: GenieXPackSpec, fullHash: Boolean): Boolean = runCatching {
        require(folder.isDirectory && ordinary(folder) == folder)
        val children = requireNotNull(folder.listFiles())
        require(children.map { it.name }.toSet() == spec.entries.map { it.name }.toSet() && children.size == spec.entries.size)
        spec.entries.forEach { entry ->
            val file = ordinary(File(folder, entry.name))
            require(file.isFile && file.length() == entry.bytes)
            if (fullHash) require(digest(file) == entry.sha256)
        }
        true
    }.getOrDefault(false)
    fun installed(context: Context): Boolean = runCatching { inventory(directory(root(context)), spec(context), false) }.getOrDefault(false)
    fun storedBytes(context: Context): Long = runCatching {
        val root = root(context)
        listOf(directory(root), ordinary(File(root, "staging"))).sumOf { folder ->
            folder.listFiles()?.filter { it.isFile && it.canonicalFile == it.absoluteFile }?.sumOf { it.length() } ?: 0L
        } + ordinary(File(root, "download.partial")).let { if (it.isFile) it.length() else 0L }
    }.getOrDefault(0L)

    /** Worker-only: callers must retain this object until the worker process ends. */
    fun acquire(context: Context): GenieXVerifiedRuntimePack {
        check(android.app.Application.getProcessName() == context.packageName + ":inference")
        check(supportedDevice()) { "This experimental NPU runtime currently supports Snapdragon 8 Elite SM8750." }
        val root = root(context)
        val (file, held) = lock(root, true)
        try {
            val folder = directory(root)
            check(inventory(folder, spec(context), true)) { "Install the verified NPU runtime in Developer options first." }
            return GenieXVerifiedRuntimePack(folder.path, MANIFEST_SHA, file, held)
        } catch (failure: Throwable) { try { held.release() } finally { file.close() }; throw failure }
    }
    private fun clearStaging(root: File, spec: GenieXPackSpec) {
        val folder = ordinary(File(root, "staging"))
        if (!folder.exists()) return
        require(folder.isDirectory)
        val names = spec.entries.map { it.name }.toSet()
        val files = requireNotNull(folder.listFiles())
        require(files.all { it.isFile && ordinary(it) == it && it.name in names })
        files.forEach { check(it.delete()) }; check(folder.delete())
    }

    suspend fun install(context: Context, progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        check(supportedDevice()) { "This phone is not supported by the experimental NPU runtime." }
        installMutex.lock()
        try {
            val root = root(context)
            val spec = spec(context)
            val (file, held) = lock(root, false)
            try {
                check(!directory(root).exists()) { "Remove the current NPU runtime before importing another copy." }
                clearStaging(root, spec)
                check(root.usableSpace > ARCHIVE_BYTES + spec.expandedBytes + 64L * 1024 * 1024) { "Free at least 350 MB of storage first." }
                val archive = ordinary(File(root, "download.partial"))
                check(!archive.exists() || archive.isFile && archive.delete())
                val connection = java.net.URL(URL).openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000; connection.readTimeout = 15_000
                try {
                    check(connection.responseCode == 200)
                    check(connection.url.protocol == "https")
                    var count = 0L
                    val hash = MessageDigest.getInstance("SHA-256")
                    connection.inputStream.use { input -> archive.outputStream().use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer); if (read < 0) break
                            count += read; check(count <= ARCHIVE_BYTES)
                            output.write(buffer, 0, read); hash.update(buffer, 0, read); progress(count, ARCHIVE_BYTES)
                        }
                    } }
                    check(count == ARCHIVE_BYTES && hash.digest().joinToString("") { "%02x".format(it) } == ARCHIVE_SHA)
                } finally { connection.disconnect() }
                val staging = ordinary(File(root, "staging")); check(staging.mkdir())
                ZipFile(archive).use { zip ->
                    val selected = zip.entries().asSequence().filter { it.name.startsWith("jni/arm64-v8a/") && !it.isDirectory }.toList()
                    check(selected.map { it.name } == spec.entries.map { "jni/arm64-v8a/" + it.name })
                    spec.entries.forEach { entry ->
                        currentCoroutineContext().ensureActive()
                        val member = zip.getEntry("jni/arm64-v8a/" + entry.name)
                        check(member.size == entry.bytes)
                        zip.getInputStream(member).use { input -> ordinary(File(staging, entry.name)).outputStream().use { output ->
                            val buffer = ByteArray(1024 * 1024); var count = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer); if (read < 0) break
                                count += read; check(count <= entry.bytes); output.write(buffer, 0, read)
                            }
                            check(count == entry.bytes)
                        } }
                    }
                }
                check(inventory(staging, spec, true))
                currentCoroutineContext().ensureActive()
                Files.move(staging.toPath(), directory(root).toPath(), StandardCopyOption.ATOMIC_MOVE)
                check(archive.delete())
            } finally { try { held.release() } finally { file.close() } }
        } finally { installMutex.unlock() }
    }

    suspend fun remove(context: Context) = withContext(Dispatchers.IO) {
        LocalVisionRuntime.stop(context)
        LocalVisionRuntime.withModelReleased("", "") {
            val root = root(context)
            val spec = spec(context)
            val (file, held) = lock(root, false)
            try {
                val target = directory(root)
                if (target.exists()) {
                    val names = spec.entries.map { it.name }.toSet()
                    val files = requireNotNull(target.listFiles())
                    check(files.all { it.isFile && ordinary(it) == it && it.name in names }) { "Unrecognized NPU files were kept." }
                    files.forEach { check(it.delete()) }
                    check(target.delete())
                }
                clearStaging(root, spec)
                val archive = ordinary(File(root, "download.partial"))
                check(!archive.exists() || archive.isFile && archive.delete())
            } finally { try { held.release() } finally { file.close() } }
        }
    }
}
