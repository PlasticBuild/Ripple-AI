package com.plasticbuild.ripple

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Code-owned transport only. A transport JSON or URL can never introduce a native catalog. */
internal object LocusNpuTransport {
    private val hashes = Regex("[a-f0-9]{64}")
    private val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    // Same GitHub HTTPS hosts as the existing production AppUpdateHttp downloader.
    private val hosts = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")
    private fun requireHash(value: String) = require(hashes.matches(value) && value.any { it != '0' })
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun secure(url: URL) {
        require(url.protocol == "https" && url.host.lowercase() in hosts && url.userInfo == null &&
            url.port in setOf(-1, 443) && url.ref == null) { "NPU transfer left the approved GitHub HTTPS hosts" }
    }
    data class Asset(val name: String, val url: String, val bytes: Long, val sha256: String) {
        init {
            require(name.matches(Regex("[A-Za-z0-9._-]{1,180}")) && bytes in 1..(1L shl 31))
            requireHash(sha256)
            val parsed = URL(url); secure(parsed)
            require(parsed.host == "github.com" && parsed.query == null &&
                parsed.path.startsWith("/PlasticBuild/Ripple-AI/releases/download/") &&
                parsed.path.endsWith("/$name") && parsed.path.split('/').none { it == ".." || it == "." })
        }
    }
    data class File(val store: String, val path: String, val bytes: Long, val sha256: String,
                    val asset: Int, val offset: Long) {
        init {
            require(store in setOf("preparation", "compiled"))
            require(path.length in 1..180 && path.split('/').size in 1..4 &&
                path.split('/').all { it.matches(Regex("[A-Za-z0-9_.-]+")) && !it.startsWith('.') })
            require(bytes in 1..(1L shl 30) && offset >= 0 && asset >= 0); requireHash(sha256)
        }
        val key: String get() = "$store/$path"
        val endInclusive: Long get() = Math.addExact(offset, bytes) - 1
    }
    class Plan(val catalogId: String, val preparationId: String, assets: List<Asset>, files: List<File>) {
        val assets = assets.toList()
        val files = files.toList()
        val totalBytes: Long
        init {
            requireHash(catalogId); requireHash(preparationId)
            require(this.assets.size in 1..8 && this.assets.map { it.name }.distinct().size == this.assets.size)
            require(this.files.isNotEmpty() && this.files.size <= 285 && this.files.map { it.key }.distinct().size == this.files.size)
            var nextAsset = 0; var nextOffset = 0L
            for (file in this.files) {
                require(nextAsset < this.assets.size)
                require(file.asset == nextAsset && file.offset == nextOffset)
                nextOffset = Math.addExact(nextOffset, file.bytes)
                require(nextOffset <= this.assets[nextAsset].bytes)
                if (nextOffset == this.assets[nextAsset].bytes) { nextAsset++; nextOffset = 0 }
            }
            require(nextAsset == this.assets.size && nextOffset == 0L)
            totalBytes = this.assets.fold(0L) { sum, asset -> Math.addExact(sum, asset.bytes) }
        }
    }

    /** One sequential installation owns every connection. No archive, disk cache, model copy, or
     * resumable pending directory is created by this provider. Store leases remain authoritative. */
    class Session(private val plan: Plan, private val checkCancelled: () -> Unit,
                  private val progress: (Long) -> Unit = {},
                  private val connector: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }) : Closeable {
        private val gate = Any()
        private val cancelled = AtomicBoolean(false)
        private var failed = false
        private var inFlight = false
        private var next = 0
        private var transferred = 0L
        private var partDigest = MessageDigest.getInstance("SHA-256")
        private val live = mutableSetOf<HttpURLConnection>()
        private fun active() {
            if (cancelled.get()) throw java.util.concurrent.CancellationException("NPU download cancelled")
            checkCancelled()
            synchronized(gate) { if (failed) throw IOException("Restart the owned incomplete NPU installation before retrying") }
        }
        private fun attach(connection: HttpURLConnection) = synchronized(gate) {
            if (cancelled.get()) { connection.disconnect(); throw java.util.concurrent.CancellationException("NPU download cancelled") }
            live += connection
        }
        private fun detach(connection: HttpURLConnection) {
            synchronized(gate) { live -= connection }
            connection.disconnect()
        }
        fun cancel() {
            cancelled.set(true)
            val connections = synchronized(gate) { failed = true; live.toList() }
            connections.forEach { it.disconnect() }
        }
        override fun close() = cancel()

        fun open(store: String, path: String, bytes: Long, sha256: String): InputStream {
            active()
            val file = synchronized(gate) {
                if (inFlight || next >= plan.files.size) throw IOException("Unexpected NPU source order")
                val expected = plan.files[next]
                if (expected.store != store || expected.path != path || expected.bytes != bytes || expected.sha256 != sha256)
                    throw IOException("NPU transport does not match the code-owned model pin")
                inFlight = true
                expected
            }
            val asset = plan.assets[file.asset]
            var url = URL(asset.url)
            var connection: HttpURLConnection? = null
            try {
                for (hop in 0..5) {
                    active(); secure(url)
                    val request = connector(url); connection = request; attach(request)
                    request.instanceFollowRedirects = false; request.useCaches = false
                    request.connectTimeout = 15_000; request.readTimeout = 30_000
                    request.setRequestProperty("Accept-Encoding", "identity")
                    request.setRequestProperty("Range", "bytes=${file.offset}-${file.endInclusive}")
                    request.setRequestProperty("User-Agent", "Ripple-LOCUS-NPU/1")
                    val code = request.responseCode
                    active()
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val destination = request.getHeaderField("Location") ?: throw IOException("NPU redirect has no destination")
                        if (hop == 5) throw IOException("Too many NPU redirects")
                        val redirected = URL(url, destination); secure(redirected)
                        detach(request); connection = null; url = redirected; continue
                    }
                    if (code != 206) throw IOException("NPU server must honor the exact byte range (HTTP $code)")
                    val contentRange = range.matchEntire(request.getHeaderField("Content-Range") ?: "")
                    if (contentRange == null || contentRange.groupValues[1].toLongOrNull() != file.offset ||
                        contentRange.groupValues[2].toLongOrNull() != file.endInclusive ||
                        contentRange.groupValues[3].toLongOrNull() != asset.bytes || request.contentLengthLong != file.bytes)
                        throw IOException("NPU server returned a different range or size")
                    val encoding = request.getHeaderField("Content-Encoding")
                    if (encoding != null && !encoding.equals("identity", true)) throw IOException("Encoded NPU ranges are forbidden")
                    return PinnedStream(file, asset, request, request.inputStream)
                }
                throw IOException("NPU redirect limit exceeded")
            } catch (error: Throwable) {
                synchronized(gate) { failed = true; inFlight = false }
                connection?.let(::detach)
                throw error
            }
        }

        private inner class PinnedStream(private val file: File, private val asset: Asset,
                                         private val connection: HttpURLConnection, private val input: InputStream) : InputStream() {
            private val digest = MessageDigest.getInstance("SHA-256")
            private var remaining = file.bytes
            private var complete = false
            private var closed = false
            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt().and(255) }
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (offset < 0 || count < 0 || offset > buffer.size - count) throw IndexOutOfBoundsException()
                if (count == 0) return 0
                if (closed) throw IOException("NPU source is closed")
                if (complete) return -1
                try {
                    active()
                    if (remaining == 0L) {
                        if (input.read() != -1) throw IOException("NPU range contained excess bytes")
                        if (hex(digest.digest()) != file.sha256) throw IOException("NPU file SHA-256 differs")
                        val endsPart = file.endInclusive + 1 == asset.bytes
                        if (endsPart && hex(partDigest.digest()) != asset.sha256) throw IOException("NPU release asset SHA-256 differs")
                        active()
                        synchronized(gate) { next++; inFlight = false; complete = true }
                        if (endsPart) partDigest = MessageDigest.getInstance("SHA-256")
                        return -1
                    }
                    val read = input.read(buffer, offset, minOf(count.toLong(), remaining).toInt())
                    if (read <= 0) throw IOException("NPU range ended before its pinned byte count")
                    active()
                    digest.update(buffer, offset, read); partDigest.update(buffer, offset, read)
                    remaining -= read; transferred = Math.addExact(transferred, read.toLong()); progress(transferred)
                    return read
                } catch (error: Throwable) {
                    synchronized(gate) { failed = true }
                    detach(connection)
                    throw error
                }
            }
            override fun close() {
                if (closed) return
                closed = true
                if (!complete) synchronized(gate) { failed = true; inFlight = false }
                try { input.close() } finally { detach(connection) }
            }
        }
        fun requireComplete() {
            active()
            synchronized(gate) { if (next != plan.files.size || inFlight || live.isNotEmpty()) throw IOException("NPU transport is incomplete") }
        }
    }
}
