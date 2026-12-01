package com.plasticbuild.ripple

import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** Small durable markers; no message text or attachment bytes are copied into an index. */
internal object ChatRecoveryMetadata {
    const val DELETED = "deleted-at"
    const val RESTORED = "restored-at"
    const val TARGET = "restore-target"
    fun marked(folder: File) = AtomicFile(File(folder, DELETED)).baseFile.exists() || File(folder, "$DELETED.bak").exists()
    fun read(folder: File, name: String): String? {
        val file = File(folder, name)
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        val bytes = AtomicFile(file).openRead().use { input ->
            val buffer = ByteArray(101); var count = 0
            while (count < buffer.size) { val read = input.read(buffer, count, buffer.size - count); if (read < 0) break; count += read }
            buffer.copyOf(count)
        }
        if (bytes.size > 100) throw IOException("Chat recovery metadata is invalid. Originals are preserved.")
        return bytes.toString(Charsets.UTF_8)
    }
    fun time(folder: File, name: String): Long? {
        val value = read(folder, name) ?: return null
        return value.toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("Chat recovery date is invalid.")
    }
    fun activityTime(folder: File, original: Long) = maxOf(original, time(folder, RESTORED) ?: original)
    fun write(folder: File, name: String, value: String) {
        require(value.length <= 100)
        val file = AtomicFile(File(folder, name)); val out = file.startWrite()
        try { out.write(value.toByteArray()); file.finishWrite(out) }
        catch (failure: Throwable) { file.failWrite(out); throw failure }
    }
}
