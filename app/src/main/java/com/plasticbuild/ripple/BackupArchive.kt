package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** A bounded, versioned, checksummed local archive. Never extracts a user-supplied path unchecked. */
internal object BackupArchive {
    const val MAX_BYTES = 1100L * 1024 * 1024
    const val MAX_FILE_BYTES = 128L * 1024 * 1024
    private const val MAX_ENTRIES = 20000
    private const val MANIFEST_LIMIT = 8L * 1024 * 1024
    private val path = Regex("[A-Za-z0-9_-]+(?:/[A-Za-z0-9_.-]+)+")
    private fun need(ok: Boolean) { if (!ok) throw IOException("This is not a valid Ripple backup, or it exceeds the supported limits.") }
    fun safeName(name: String): Boolean = name.length <= 240 && path.matches(name) &&
        name.split('/').none { it == "." || it == ".." || it.startsWith('.') }

    fun digest(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun copy(input: InputStream, output: OutputStream, limit: Long): Long {
        var total = 0L; val buffer = ByteArray(65536)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("Backup interrupted.")
            val n = input.read(buffer); if (n < 0) return total
            total += n; need(total <= limit); output.write(buffer, 0, n)
        }
    }
    fun pack(directory: File, archive: File, kind: String) {
        need(kind in setOf("history", "settings"))
        val trustedRoot = directory.canonicalFile
        val files = directory.walkTopDown().filter { it.isFile }.toList()
        need(files.size <= MAX_ENTRIES)
        val entries = JSONArray(); var total = 0L
        files.forEach { file ->
            val name = file.relativeTo(directory).invariantSeparatorsPath
            // Android may expose the app root through /data/user/0 -> /data/data.
            // Resolve that trusted root once, while still refusing links within the archive tree.
            need(safeName(name) && file.canonicalFile == File(trustedRoot, name).absoluteFile && file.length() <= MAX_FILE_BYTES)
            total += file.length(); need(total <= MAX_BYTES)
            entries.put(JSONObject().put("name", name).put("bytes", file.length()).put("sha256", digest(file)))
        }
        val manifest = JSONObject().put("format", "ripple-backup").put("version", 1).put("kind", kind)
            .put("createdAt", System.currentTimeMillis()).put("entries", entries)
        val manifestBody = try { JsonUtf8RequestBody.encode(manifest, MANIFEST_LIMIT.toInt()) }
        catch (_: JsonUtf8RequestBody.BodyLimitException) {
            throw IOException("This is not a valid Ripple backup, or it exceeds the supported limits.")
        }
        try {
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json")); manifestBody.writeToAndRelease(zip); zip.closeEntry()
                files.forEach { file ->
                    zip.putNextEntry(ZipEntry(file.relativeTo(directory).invariantSeparatorsPath))
                    file.inputStream().use { copy(it, zip, MAX_FILE_BYTES) }; zip.closeEntry()
                }
            }
        } finally { manifestBody.close() }
        need(archive.length() <= MAX_BYTES)
    }
    fun unpack(archive: File, directory: File, kind: String) {
        need(archive.length() <= MAX_BYTES && !directory.exists()); need(directory.mkdirs())
        ZipFile(archive).use { zip ->
            val entries = mutableListOf<ZipEntry>()
            val enumeration = zip.entries()
            while (enumeration.hasMoreElements()) { need(entries.size < MAX_ENTRIES + 1); entries += enumeration.nextElement() }
            need(entries.map { it.name }.distinct().size == entries.size && entries.none { it.isDirectory })
            val header = entries.singleOrNull { it.name == "manifest.json" } ?: throw IOException("Missing Ripple backup manifest.")
            val bytes = java.io.ByteArrayOutputStream()
            zip.getInputStream(header).use { copy(it, bytes, MANIFEST_LIMIT) }
            val json = JSONObject(bytes.toString("UTF-8"))
            need(json.getString("format") == "ripple-backup" && json.getInt("version") == 1 && json.getString("kind") == kind)
            val expected = json.getJSONArray("entries"); need(expected.length() == entries.size - 1)
            val names = mutableSetOf<String>(); var total = 0L
            for (i in 0 until expected.length()) {
                val row = expected.getJSONObject(i); val name = row.getString("name"); val size = row.getLong("bytes")
                need(safeName(name) && names.add(name) && size in 0..MAX_FILE_BYTES)
                val hash = row.getString("sha256"); need(Regex("[a-f0-9]{64}").matches(hash))
                total += size; need(total <= MAX_BYTES)
                val entry = zip.getEntry(name) ?: throw IOException("Incomplete Ripple backup.")
                need(entry.size == size)
                val file = File(directory, name)
                need(file.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath()))
                need(file.parentFile.isDirectory || file.parentFile.mkdirs())
                val actual = zip.getInputStream(entry).use { input -> file.outputStream().use { copy(input, it, size) } }
                need(actual == size && digest(file) == hash)
            }
            need(entries.all { it.name == "manifest.json" || it.name in names })
        }
    }
}
