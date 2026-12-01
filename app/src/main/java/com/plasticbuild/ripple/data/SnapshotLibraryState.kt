package com.plasticbuild.ripple.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Properties

/** Immutable verified sidecars keep library changes separate from original capture/analysis bytes. */
internal object SnapshotLibraryState {
    const val MAX_BYTES = 4096
    private val pattern = Regex("([0-9]{1,19}_[a-f0-9]{32})\\.library\\.([a-f0-9]{64})\\.properties")
    fun snapshotId(name: String) = pattern.matchEntire(name.removeSuffix(".pending"))?.groupValues?.get(1)
    fun collectionName(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }?.also {
        require(it.length <= 48 && it.none { c -> c.isISOControl() }) { "Use a collection name of 1–48 characters." }
    }
    fun name(snapshot: Snapshot, bytes: ByteArray) = "${snapshot.id}.library.${MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }}.properties"
    fun encode(snapshot: Snapshot): ByteArray = ByteArrayOutputStream().also { output ->
        Properties().apply {
            setProperty("version", "1"); setProperty("id", snapshot.id)
            setProperty("revision", snapshot.libraryRevision.toString())
            snapshot.collectionName?.let { setProperty("collection", collectionName(it)) }
            snapshot.deletedAt?.let { setProperty("deletedAt", it.toString()) }
            snapshot.restoredAt?.let { setProperty("restoredAt", it.toString()) }
        }.store(output, null)
    }.toByteArray().also { require(it.size <= MAX_BYTES) }
    fun decode(snapshot: Snapshot, filename: String, bytes: ByteArray): Snapshot {
        try {
            require(bytes.size in 1..MAX_BYTES && name(snapshot, bytes) == filename)
            val p = Properties().apply { bytes.inputStream().use(::load) }
            require(p.getProperty("version") == "1" && p.getProperty("id") == snapshot.id)
            val revision = p.getProperty("revision").toLong().also { require(it > 0) }
            fun time(key: String) = p.getProperty(key)?.toLong()?.also { require(it > 0) }
            return snapshot.copy(collectionName = collectionName(p.getProperty("collection")), deletedAt = time("deletedAt"),
                restoredAt = time("restoredAt"), libraryRevision = revision)
        } catch (failure: Exception) { throw IOException("Snapshot library metadata could not be verified. Originals are preserved.", failure) }
    }
    fun current(snapshot: Snapshot, states: List<Pair<String, ByteArray>>): Snapshot {
        val decoded = states.map { (name, bytes) -> decode(snapshot, name, bytes) }
        val latest = decoded.maxByOrNull { it.libraryRevision } ?: return snapshot
        if (decoded.any { it.libraryRevision == latest.libraryRevision && it != latest })
            throw IOException("Conflicting snapshot library states. Originals are preserved.")
        return latest
    }
    fun retained(snapshot: Snapshot, now: Long, historyDays: Int, trashDays: Int): Boolean = snapshot.deletedAt?.let {
        trashDays > 0 && it > now - trashDays * 86_400_000L
    } ?: (snapshot.pinned || historyDays == 0 || (snapshot.restoredAt ?: snapshot.capturedAt) > now - historyDays * 86_400_000L)
}

internal fun Snapshot.captureRecord() = copy(collectionName = null, deletedAt = null, restoredAt = null, libraryRevision = 0)
