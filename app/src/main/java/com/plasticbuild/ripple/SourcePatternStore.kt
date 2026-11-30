package com.plasticbuild.ripple

import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal data class StoredSourcePatterns(val manifest: SourcePatternManifest, val updatedAt: Long)

/** One complete validated record, backup-excluded by its caller. */
internal class SourcePatternStore(file: File) {
    private val atomic = AtomicFile(file)
    fun read(): StoredSourcePatterns? {
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return null
        val bytes = atomic.openRead().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > SourcePatternSchema.MAX_BYTES + 1024) throw IOException("Stored patterns are too large")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        require(SourcePatternSchema.keys(json) == setOf("storageSchema", "updatedAt", "manifest")) { "Invalid stored patterns" }
        require(SourcePatternSchema.integer(json.opt("storageSchema")) == 1L) { "Invalid stored pattern schema" }
        val updatedAt = SourcePatternSchema.integer(json.opt("updatedAt")) ?: throw IllegalArgumentException("Invalid pattern date")
        require(updatedAt > 0) { "Invalid pattern date" }
        val manifest = json.opt("manifest") as? JSONObject ?: throw IllegalArgumentException("Invalid stored manifest")
        return StoredSourcePatterns(SourcePatternSchema.parse(manifest.toString().toByteArray(Charsets.UTF_8)), updatedAt)
    }
    fun install(bytes: ByteArray, now: Long): StoredSourcePatterns {
        val before = read()
        val manifest = SourcePatternSchema.parse(bytes)
        if (before != null && manifest.version == before.manifest.version) {
            require(manifest == before.manifest) { "Pattern version must increase when rules change" }
            return before
        }
        require(manifest.version > (before?.manifest?.version ?: 0)) { "Pattern version must increase" }
        require(now > 0) { "Invalid pattern date" }
        val data = JSONObject().put("storageSchema", 1).put("updatedAt", now).put("manifest", manifest.json())
            .toString().toByteArray(Charsets.UTF_8)
        require(data.size <= SourcePatternSchema.MAX_BYTES + 1024) { "Stored patterns are too large" }
        atomic.baseFile.parentFile?.mkdirs()
        val output = atomic.startWrite()
        try { output.write(data); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        return StoredSourcePatterns(manifest, now)
    }
    fun reset() = atomic.delete()
}
