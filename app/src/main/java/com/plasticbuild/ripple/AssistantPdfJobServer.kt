package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One explicitly requested chat operation. No arbitrary file path or browser download is used. */
internal class AssistantPdfJobServer(
    private val plan: JSONObject,
    private val inputs: List<Input>,
    private val openAsset: (String) -> InputStream,
    private val progress: (String) -> Unit,
    private val complete: (List<Output>) -> Unit,
    private val failed: (FailureReason) -> Unit,
    private val nativeOcr: PdfNativeOcr? = null,
    private val afterTerminalResponse: (TerminalResponse) -> Unit = {},
    private val visual: InlinePdfVisualPage? = null,
    private val onStartup: (RippleDocStartup.Event) -> Unit = {},
) : Closeable {
    enum class FailureReason { USER_CANCELLED, ENGINE_FAILURE }
    enum class TerminalResponse { SUCCESS, USER_CANCELLED, ENGINE_FAILURE }
    data class Input(val name: String, val mime: String, val bytes: ByteArray)
    data class Output(val name: String, val mime: String, val bytes: ByteArray)
    private val token = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    /** Native/extension memory only. Never inject this separate access credential into web content. */
    val assetAccess = "doc-" + ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val assetActive = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private val terminal = AtomicBoolean(false)
    private val publishGuard = Any()
    private val socket = ServerSocket().apply {
        try {
            require(inputs.size in (if (visual?.selection?.allowsEmptyInputs == true) 0 else 1)..6 && inputs.all { it.bytes.size in 1..MAX_FILE } && inputs.sumOf { it.bytes.size.toLong() } <= MAX_BATCH)
            if (visual != null) {
                val steps = plan.getJSONArray("steps")
                require(steps.length() == 1 && steps.getJSONObject(0).getString("tool") == visual.selection.route &&
                    steps.getJSONObject(0).getJSONObject("params").length() == 0)
            }
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 12)
        } catch (failure: Throwable) { close(); throw failure }
    }
    private val clients = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        { task -> Thread(task, "assistant-pdf-job").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val outputs = linkedMapOf<String, Output>()
    private var outputBytes = 0L
    val authority = "127.0.0.1:${socket.localPort}"
    private val origin = "http://$authority"
    private val prefix = "/_ripple/job/$token/"
    val entryUrl = "$origin${visual?.entryPath ?: "/ripple-assistant-pdf.html"}?job=$token"

    init {
        Thread({
            while (!closed.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                clients.add(client)
                try { workers.execute { serve(client) } }
                catch (_: java.util.concurrent.RejectedExecutionException) { clients.remove(client); runCatching { client.close() } }
            }
        }, "assistant-pdf-job-listener").apply { isDaemon = true; start() }
    }

    private fun serve(client: Socket) {
        try {
            client.use {
                client.soTimeout = 10_000
                val input = client.getInputStream().buffered(64 * 1024)
                val output = client.getOutputStream().buffered(64 * 1024)
                val request = try { Request.read(input, authority) } catch (_: Exception) { error(output, 400); return }
                val path = URI(request.target).rawPath
                if (nativeOcr?.handles(request.target) == true) {
                    if (terminal.get() || closed.get()) { error(output, 410); return }
                    val result = nativeOcr.respond(authority, request.method, request.target, request.headers, request.length, input)
                    try { synchronized(publishGuard) {
                        if (terminal.get() || closed.get()) error(output, 410)
                        else { headers(output, result.status, "application/json", result.bytes.size); output.write(result.bytes); output.flush() }
                    } }
                    finally { result.bytes.fill(0) }
                    return
                }
                if (path.startsWith("/_ripple/")) {
                    // No CORS/preflight handler. A foreign origin cannot read or submit job data.
                    if (!path.startsWith(prefix) || request.headers["x-ripple-job"] != token ||
                        request.headers["origin"]?.let { it != origin } == true ||
                        request.headers["sec-fetch-site"]?.let { it != "same-origin" } == true ||
                        (request.method == "POST" && request.headers["origin"] != origin)) { error(output, 403); return }
                    if (terminal.get() || closed.get()) { error(output, 410); return }
                    job(request, input, output, path.removePrefix(prefix))
                } else {
                    if (request.method !in setOf("GET", "HEAD") || request.length != 0) { error(output, 405); return }
                    if (!assetAllowed(request)) { error(output, 403); return }
                    asset(request, output)
                }
            }
        } catch (_: Exception) {
            // No request URLs, input names, document data, passwords or engine errors are logged.
        } finally { clients.remove(client); runCatching { client.close() } }
    }

    private fun job(request: Request, input: InputStream, output: OutputStream, route: String) {
        when {
            request.method == "GET" && request.length == 0 && route == "plan" -> {
                val manifest = JSONObject(plan.toString()).put("version", 1)
                if (visual != null) manifest.put("mode", "visual").put("visual", JSONObject()
                    .put("route", visual.selection.route).put("title", visual.selection.title).put("allowCloseWithoutExport", true))
                manifest.put("inputs", JSONArray().apply { inputs.forEachIndexed { index, file ->
                    put(JSONObject().put("id", index.toString()).put("name", file.name).put("mime", file.mime).put("bytes", file.bytes.size))
                } })
                bytes(output, manifest.toString().toByteArray(), "application/json")
                runCatching { onStartup(RippleDocStartup.Event.PLAN_JSON_FLUSHED) }
            }
            request.method == "GET" && request.length == 0 && Regex("inputs/[0-5]").matches(route) -> {
                val file = inputs.getOrNull(route.substringAfter('/').toInt()) ?: return error(output, 404)
                bytes(output, file.bytes, "application/octet-stream")
                runCatching { onStartup(RippleDocStartup.Event.INPUT_BYTES_FLUSHED) }
            }
            request.method == "POST" && Regex("outputs/[a-zA-Z0-9_-]{1,64}").matches(route) -> {
                if (request.headers["content-type"]?.substringBefore(';') != "application/octet-stream" || request.length !in 1..MAX_FILE) return error(output, 400)
                val values = query(request.target)
                if (values.keys != setOf("name", "mime", "sha256")) return error(output, 400)
                val name = values.getValue("name")
                val mime = values.getValue("mime")
                val sha = values.getValue("sha256")
                if (name.isBlank() || name.length > 160 || name.any { it.isISOControl() || it == '/' || it == '\\' } ||
                    mime.length > 160 || !Regex("[a-f0-9]{64}").matches(sha)) return error(output, 400)
                val id = route.substringAfter('/')
                val data = readExact(input, request.length)
                if (hash(data) != sha) { data.fill(0); return error(output, 400) }
                synchronized(outputs) {
                    if (terminal.get() || closed.get() || outputs.size >= 6 || id in outputs || outputBytes + data.size > MAX_BATCH) {
                        data.fill(0); return error(output, 409)
                    }
                    outputs[id] = Output(name, mime, data); outputBytes += data.size
                }
                bytes(output, "{}".toByteArray(), "application/json")
            }
            request.method == "POST" && route in setOf("complete", "fail", "progress") -> {
                if (request.length !in 2..16_384 || request.headers["content-type"]?.substringBefore(';') != "application/json") return error(output, 400)
                val record = try { JSONObject(String(readExact(input, request.length), Charsets.UTF_8)) } catch (_: Exception) { return error(output, 400) }
                if (route == "progress") {
                    // Engine progress is a fixed status string; filenames and document excerpts are never displayed here.
                    progress("Processing your document on this device…")
                    bytes(output, "{}".toByteArray(), "application/json")
                } else if (route == "fail") {
                    val cancelled = record.opt("cancelled") as? Boolean ?: return error(output, 400)
                    if (!synchronized(publishGuard) { !closed.get() && terminal.compareAndSet(false, true) }) return error(output, 409)
                    nativeOcr?.close()
                    failed(if (cancelled) FailureReason.USER_CANCELLED else FailureReason.ENGINE_FAILURE)
                    bytes(output, "{}".toByteArray(), "application/json")
                    afterTerminalResponse(if (cancelled) TerminalResponse.USER_CANCELLED else TerminalResponse.ENGINE_FAILURE)
                } else {
                    val ids = record.optJSONArray("outputs") ?: return error(output, 400)
                    val closedWithoutExport = if (record.has("closedWithoutExport"))
                        record.opt("closedWithoutExport") as? Boolean ?: return error(output, 400) else false
                    if (closedWithoutExport && visual == null) return error(output, 400)
                    val result = synchronized(outputs) {
                        val selected = (0 until ids.length()).map { ids.optString(it) }
                        val noExportClose = visual != null && closedWithoutExport && selected.isEmpty() && outputs.isEmpty()
                        if (!noExportClose && (selected.isEmpty() || closedWithoutExport || selected.size > 6 || selected.distinct().size != selected.size || selected.toSet() != outputs.keys)) return error(output, 400)
                        if (!synchronized(publishGuard) { !closed.get() && terminal.compareAndSet(false, true) }) return error(output, 409)
                        selected.map { requireNotNull(outputs[it]).let { file -> file.copy(bytes = file.bytes.copyOf()) } }
                    }
                    nativeOcr?.close()
                    complete(result)
                    bytes(output, "{}".toByteArray(), "application/json")
                    afterTerminalResponse(TerminalResponse.SUCCESS)
                }
            }
            else -> error(output, 405)
        }
    }

    /** Deny new asset access before cleanup; owner socket closure terminates in-flight responses. */
    fun revokeAssetAccess() { assetActive.set(false) }
    private fun assetAllowed(request: Request) = assetActive.get() && !closed.get() && !terminal.get() &&
        request.headers["x-ripple-document"] == assetAccess

    private fun asset(request: Request, output: OutputStream) {
        if (!assetAllowed(request)) { error(output, 403); return }
        val path = OfflinePdfAssets.path(request.target) ?: return error(output, 403)
        for (candidate in OfflinePdfAssets.candidates(path)) {
            val selected = try { openAsset(OfflinePdfAssets.source(candidate)) } catch (_: java.io.IOException) { continue }
            selected.use {
                if (candidate.endsWith(".html") && (nativeOcr != null || visual?.ownsHtml("/$candidate") == true)) {
                    val visualBytes = if (visual?.ownsHtml("/$candidate") == true) visual.inject("/$candidate", token, it) else null
                    val data = if (nativeOcr != null) nativeOcr.injectHtml(visualBytes?.inputStream() ?: it)
                        else requireNotNull(visualBytes)
                    // Recheck after bounded HTML preparation; never block Main revocation on socket I/O.
                    if (!assetAllowed(request)) { error(output, 403); return }
                    headers(output, 200, OfflinePdfAssets.mime(candidate), data.size)
                    if (request.method == "GET") output.write(data)
                    output.flush()
                    assetFlushed(request, candidate)
                    return
                }
                if (!assetAllowed(request)) { error(output, 403); return }
                headers(output, 200, OfflinePdfAssets.mime(candidate), encoding = OfflinePdfAssets.contentEncoding(candidate))
                if (request.method == "GET") it.copyTo(output, 64 * 1024)
                output.flush()
                assetFlushed(request, candidate)
            }
            return
        }
        error(output, 404)
    }

    private fun assetFlushed(request: Request, candidate: String) {
        if (request.method != "GET") return
        val event = when (candidate) {
            (visual?.entryPath?.removePrefix("/") ?: "ripple-assistant-pdf.html") -> RippleDocStartup.Event.ENTRY_HTML_FLUSHED
            "ripple-chat-visual.js" -> RippleDocStartup.Event.VISUAL_SCRIPT_FLUSHED
            "ripple-chat-visual.css" -> RippleDocStartup.Event.VISUAL_STYLE_FLUSHED
            else -> return
        }
        runCatching { onStartup(event) } // Observational only; never changes the HTTP outcome.
    }

    private fun bytes(output: OutputStream, data: ByteArray, mime: String) {
        headers(output, 200, mime, data.size); output.write(data); output.flush()
    }
    private fun error(output: OutputStream, code: Int) { headers(output, code, "text/plain", 0); output.flush() }
    private fun headers(output: OutputStream, code: Int, mime: String, length: Int? = null, encoding: String? = null) {
        val value = buildString {
            append("HTTP/1.1 $code ${if (code == 200) "OK" else "Rejected"}\r\nConnection: close\r\nContent-Type: $mime\r\n")
            if (length != null) append("Content-Length: $length\r\n")
            if (encoding != null) append("Content-Encoding: $encoding\r\n")
            OfflinePdfAssets.headers.forEach { (name, content) -> append("$name: $content\r\n") }
            append("\r\n")
        }
        output.write(value.toByteArray(Charsets.US_ASCII))
    }
    override fun close() {
        revokeAssetAccess()
        if (!closed.compareAndSet(false, true)) return
        nativeOcr?.close()
        runCatching { socket.close() }; clients.forEach { runCatching { it.close() } }
        clients.clear(); workers.shutdownNow()
        synchronized(outputs) { outputs.values.forEach { it.bytes.fill(0) }; outputs.clear(); outputBytes = 0 }
        inputs.forEach { it.bytes.fill(0) }
    }

    internal data class Request(val method: String, val target: String, val headers: Map<String, String>, val length: Int) {
        companion object {
            fun read(input: InputStream, authority: String): Request {
                var total = 0
                fun line(): String {
                    val result = ByteArrayOutputStream()
                    while (true) {
                        val char = input.read(); require(char >= 0 && ++total <= 16_384)
                        if (char == 13) { require(input.read() == 10 && ++total <= 16_384); return result.toString("US-ASCII") }
                        require(char in 32..126 && result.size() < 4096); result.write(char)
                    }
                }
                val start = line().split(' ')
                require(start.size == 3 && start[0] in setOf("GET", "HEAD", "POST") && start[2] == "HTTP/1.1")
                require(OfflinePdfAssets.path(start[1]) != null)
                val headers = linkedMapOf<String, String>()
                repeat(64) {
                    val raw = line()
                    if (raw.isEmpty()) {
                        require(headers["host"] == authority && "transfer-encoding" !in headers)
                        val size = headers["content-length"]?.also { require(Regex("0|[1-9][0-9]{0,7}").matches(it)) }?.toInt() ?: 0
                        require(size in 0..MAX_FILE && (start[0] == "POST" || size == 0))
                        return Request(start[0], start[1], headers, size)
                    }
                    val name = raw.substringBefore(':').lowercase(Locale.ROOT)
                    require(':' in raw && name.matches(Regex("[a-z0-9!#$%&'*+.^_`|~-]+")) && name !in headers)
                    headers[name] = raw.substringAfter(':').trim()
                }
                error("Too many headers")
            }
        }
    }
    companion object {
        private const val MAX_FILE = 12 * 1024 * 1024
        private const val MAX_BATCH = 24L * 1024 * 1024
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun readExact(input: InputStream, count: Int): ByteArray {
            val data = ByteArray(count); var offset = 0
            while (offset < count) { val read = input.read(data, offset, count - offset); require(read > 0); offset += read }
            return data
        }
        private fun query(target: String): Map<String, String> {
            val raw = URI(target).rawQuery ?: return emptyMap()
            require(raw.length <= 2048)
            val result = linkedMapOf<String, String>()
            raw.split('&').forEach {
                require('=' in it)
                val name = URLDecoder.decode(it.substringBefore('='), "UTF-8")
                require(name !in result)
                result[name] = URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
            return result
        }
    }
}
