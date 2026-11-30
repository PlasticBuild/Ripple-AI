package com.plasticbuild.ripple

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Public APK assets plus authenticated, transient per-page OCR; no document/file storage. */
internal class OfflinePdfServer(private val nativeOcr: PdfNativeOcr? = null, private val openAsset: (String) -> InputStream) : Closeable {
    private val closed = AtomicBoolean(false)
    private val listener = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16) }
    private val clients = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(24),
        { job -> Thread(job, "offline-pdf-asset").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    val authority: String = "127.0.0.1:${listener.localPort}"
    // Bundle links are root-relative. The nonce identifies this workspace without changing their base.
    val entryUrl: String = "http://$authority/?session=${UUID.randomUUID()}"

    init {
        Thread({
            while (!closed.get()) {
                val client = try { listener.accept() } catch (_: Exception) { break }
                clients.add(client)
                if (closed.get()) { clients.remove(client); runCatching { client.close() }; break }
                try { workers.execute { serve(client) } }
                catch (_: java.util.concurrent.RejectedExecutionException) { clients.remove(client); runCatching { client.close() } }
            }
        }, "offline-pdf-listener").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = 5_000
                val source = client.getInputStream().buffered(64 * 1024)
                val output = client.getOutputStream().buffered(64 * 1024)
                val full = if (nativeOcr != null) try { AssistantPdfJobServer.Request.read(source, authority) }
                    catch (_: Exception) { writeError(output, 400, "Bad Request"); return } else null
                if (full != null && nativeOcr?.handles(full.target) == true) {
                    val result = nativeOcr.respond(authority, full.method, full.target, full.headers, full.length, source)
                    try { writeHeaders(output, result.status, if (result.status == 200) "OK" else "Rejected", "application/json"); output.write(result.bytes); output.flush() }
                    finally { result.bytes.fill(0) }
                    return
                }
                if (full != null && full.length != 0) { writeError(output, 400, "Bad Request"); return }
                val request = if (full != null) OfflinePdfHttp.Request(full.method, full.target)
                    else try { OfflinePdfHttp.read(source, authority) }
                    catch (_: Exception) { writeError(output, 400, "Bad Request"); return }
                if (request.method !in setOf("GET", "HEAD")) { writeError(output, 405, "Method Not Allowed"); return }
                val path = OfflinePdfAssets.path(request.target)
                if (path == null) { writeError(output, 403, "Blocked"); return }
                var selected: InputStream? = null
                var selectedPath = ""
                for (candidate in OfflinePdfAssets.candidates(path)) {
                    try { selected = openAsset(OfflinePdfAssets.source(candidate)); selectedPath = candidate; break }
                    catch (_: java.io.IOException) { }
                }
                val input = selected ?: run { writeError(output, 404, "Not Found"); return }
                input.use {
                    if (selectedPath.endsWith(".html") && nativeOcr != null) {
                        val data = nativeOcr.injectHtml(it)
                        writeHeaders(output, 200, "OK", OfflinePdfAssets.mime(selectedPath))
                        if (request.method == "GET") output.write(data)
                        output.flush()
                        return
                    }
                    writeHeaders(output, 200, "OK", OfflinePdfAssets.mime(selectedPath), OfflinePdfAssets.contentEncoding(selectedPath))
                    if (request.method == "GET") it.copyTo(output, 64 * 1024)
                    output.flush()
                }
            }
        } catch (_: Exception) {
            // A browser close, timeout or missing asset ends only this connection; URLs are not logged.
        } finally { clients.remove(socket); runCatching { socket.close() } }
    }

    private fun writeError(output: OutputStream, code: Int, reason: String) {
        writeHeaders(output, code, reason, "text/plain; charset=utf-8")
        output.write(reason.toByteArray(Charsets.UTF_8)); output.flush()
    }

    private fun writeHeaders(output: OutputStream, code: Int, reason: String, mime: String, encoding: String? = null) {
        val headers = buildString {
            append("HTTP/1.1 $code $reason\r\nConnection: close\r\nContent-Type: $mime\r\n")
            append("Accept-Ranges: none\r\n")
            if (encoding != null) append("Content-Encoding: $encoding\r\n")
            OfflinePdfAssets.headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        nativeOcr?.close()
        runCatching { listener.close() }
        clients.forEach { runCatching { it.close() } }
        clients.clear(); workers.shutdownNow()
    }
}

/** Strict bounded parser: absolute targets, rebinding Host headers and request bodies are refused. */
internal object OfflinePdfHttp {
    data class Request(val method: String, val target: String)
    fun read(input: InputStream, authority: String): Request {
        var total = 0
        fun line(): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                require(value >= 0 && ++total <= 16_384) { "Incomplete or oversized request." }
                if (value == 13) { require(input.read() == 10 && ++total <= 16_384); break }
                require(value in 32..126 && bytes.size() < 4_096) { "Invalid request line." }
                bytes.write(value)
            }
            return bytes.toString(Charsets.US_ASCII.name())
        }
        val request = line().split(' ')
        require(request.size == 3 && request[0].matches(Regex("[A-Z]{1,16}")) && request[2] == "HTTP/1.1")
        val headers = linkedMapOf<String, String>()
        repeat(64) {
            val raw = line()
            if (raw.isEmpty()) {
                require(headers["host"] == authority && headers["transfer-encoding"] == null &&
                    (headers["content-length"] == null || headers["content-length"] == "0"))
                require(OfflinePdfAssets.path(request[1]) != null)
                return Request(request[0], request[1])
            }
            val name = raw.substringBefore(':').lowercase(Locale.ROOT)
            require(raw.contains(':') && name.matches(Regex("[a-z0-9!#$%&'*+.^_`|~-]+")) && name !in headers)
            headers[name] = raw.substringAfter(':').trim()
        }
        error("Too many request headers.")
    }
}
