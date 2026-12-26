package com.plasticbuild.ripple.data

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Immutable, content-addressed sidecars: a failed cache update never truncates the old result. */
internal object SnapshotAnalysisCache {
    const val MAX_BYTES = 512 * 1024
    private val NAME = Regex("([0-9]{1,19}_[a-f0-9]{32})\\.analysis\\.([a-f0-9]{64})\\.json")
    fun snapshotId(name: String): String? = NAME.matchEntire(name.removeSuffix(".pending"))?.groupValues?.get(1)
    fun name(id: String, bytes: ByteArray): String = "$id.analysis.${hash(bytes)}.json"
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun read(input: InputStream): ByteArray {
        // Most sidecars are small. Grow only as data arrives, never beyond the cap.
        var result = ByteArray(4096)
        var offset = 0
        while (offset < MAX_BYTES) {
            if (offset == result.size) result = result.copyOf(minOf(result.size * 2, MAX_BYTES))
            val n = input.readSnapshotChunk(result, offset)
            if (n < 0) return result.copyOf(offset)
            offset += n
        }
        if (input.read() != -1) throw IOException("Snapshot analysis exceeds 512 KB.")
        return result
    }
    fun validate(snapshot: Snapshot, bytes: ByteArray): Long {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) throw IOException("Snapshot analysis exceeds 512 KB.")
        try {
            val json = bytes.toString(Charsets.UTF_8)
            // Bound parser nesting too: the user-selected directory can be edited outside CTS.
            var depth = 0; var quoted = false; var escaped = false
            for (c in json) {
                if (quoted) { if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false }
                else when (c) { '"' -> quoted = true; '{', '[' -> { depth++; require(depth <= 32) }; '}', ']' -> depth-- }
            }
            val data = JSONObject(json)
            require(data.getInt("version") == 1 && data.getString("snapshotId") == snapshot.id &&
                data.getLong("capturedAt") == snapshot.capturedAt && data.getInt("width") == snapshot.width &&
                data.getInt("height") == snapshot.height && data.getLong("completedAt") > 0L)
            return data.getLong("completedAt")
        } catch (failure: Exception) { throw IOException("The analysis does not match this snapshot.", failure) }
    }
    fun verified(snapshot: Snapshot, name: String, bytes: ByteArray): Long? = try {
        if (SnapshotAnalysisCache.name(snapshot.id, bytes) != name) null else validate(snapshot, bytes)
    } catch (_: IOException) { null }
}
