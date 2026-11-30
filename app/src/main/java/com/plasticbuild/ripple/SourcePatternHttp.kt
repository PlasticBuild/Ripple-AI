package com.plasticbuild.ripple

import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Public HTTPS JSON only. Uses the existing public address/header guards and pins
 * every connection to a checked DNS address; redirects are checked again. */
internal object SourcePatternHttp {
    private val dns = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        { task -> Thread(task, "ripple-pattern-dns").apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }
    private suspend fun resolve(host: String): List<InetAddress> = suspendCancellableCoroutine { continuation ->
        try {
            val future = dns.submit {
                try { val found = InetAddress.getAllByName(host).toList(); if (continuation.isActive) continuation.resume(found) }
                catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
            }
            continuation.invokeOnCancellation { future.cancel(true); dns.remove(future as Runnable) }
        } catch (_: java.util.concurrent.RejectedExecutionException) { continuation.resumeWithException(IOException("Pattern DNS is busy")) }
    }
    suspend fun fetch(url: String): ByteArray = withContext(Dispatchers.IO) {
        coroutineScope {
            val active = AtomicReference<Socket?>()
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { active.get()?.close() } }
            }
            fun checkpoint() { ensureActive() }
            try {
                var current = PublicWebReader.safeUrl(url) ?: throw IOException("Pattern URL is not public HTTPS")
                repeat(PublicWebReader.MAX_REDIRECTS + 1) { hop ->
                    checkpoint()
                    OnlineRequestGuard.requireAllowed(current)
                    val uri = URI(current); val host = uri.host.removePrefix("[").removeSuffix("]")
                    val addresses = PublicWebReader.checkedAddresses(resolve(host))
                    checkpoint()
                    var connected: Socket? = null
                    var lastFailure: IOException? = null
                    for (address in addresses.sortedBy { it.address.size }.take(2)) {
                        checkpoint()
                        val candidate = Socket(); active.set(candidate)
                        try { candidate.connect(InetSocketAddress(address, 443), 1500); connected = candidate; break }
                        catch (failure: IOException) { candidate.close(); lastFailure = failure }
                    }
                    val socket = connected ?: throw (lastFailure ?: IOException("Pattern connection failed"))
                    checkpoint()
                    val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, 443, true) as SSLSocket
                    active.set(tls); tls.soTimeout = 3000
                    tls.sslParameters = tls.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                        if (':' !in host && !host.all { it.isDigit() || it == '.' }) serverNames = listOf(SNIHostName(host))
                    }
                    tls.startHandshake(); checkpoint()
                    val path = uri.rawPath.ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
                    OnlineRequestGuard.requireAllowed(current)
                    tls.outputStream.write(("GET $path HTTP/1.1\r\nHost: ${uri.host}\r\nAccept: application/json\r\n" +
                        "Accept-Encoding: identity\r\nUser-Agent: Ripple-Source-Patterns/1\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    tls.outputStream.flush()
                    val input = tls.inputStream.buffered()
                    val head = PublicHttpHeaders.read(input, ::checkpoint)
                    if (head.status in setOf(301, 302, 303, 307, 308)) {
                        tls.close(); active.set(null)
                        if (hop == PublicWebReader.MAX_REDIRECTS) throw IOException("Too many pattern redirects")
                        current = PublicWebReader.redirectUrl(current, head.headers["location"].orEmpty())
                            ?: throw IOException("Unsafe pattern redirect")
                        return@repeat
                    }
                    if (head.status != 200) throw IOException("Pattern HTTP response ${head.status}")
                    validateContent(head.headers["content-type"], head.headers["content-encoding"])
                    val bytes = readBody(input, head.headers["content-length"], head.headers["transfer-encoding"], ::checkpoint)
                    tls.close(); active.set(null); checkpoint()
                    return@coroutineScope bytes
                }
                throw IOException("Too many pattern redirects")
            } finally { cancellation.cancel(); runCatching { active.getAndSet(null)?.close() } }
        }
    }
    internal fun validateContent(type: String?, encoding: String?) {
        val media = type.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        if (media != "application/json" && !Regex("application/[a-z0-9.+-]+\\+json").matches(media))
            throw IOException("Pattern feed must return JSON")
        val charset = Regex("charset\\s*=\\s*[\"']?([^;\\s\"']+)", RegexOption.IGNORE_CASE)
            .find(type.orEmpty())?.groupValues?.get(1)
        if (charset != null && !charset.equals("utf-8", true)) throw IOException("Pattern feed must use UTF-8")
        if (!encoding.isNullOrBlank() && !encoding.equals("identity", true)) throw IOException("Unsupported pattern encoding")
    }
    internal fun readBody(input: InputStream, length: String?, transfer: String?, checkpoint: () -> Unit = {}): ByteArray {
        if (length != null && transfer != null) throw IOException("Ambiguous pattern length")
        val expected = length?.toLongOrNull()
        if (length != null && (expected == null || expected < 0 || expected > SourcePatternSchema.MAX_BYTES))
            throw IOException("Pattern response is too large or invalid")
        if (transfer != null && !transfer.equals("chunked", true)) throw IOException("Unsupported pattern transfer")
        val output = ByteArrayOutputStream(); val buffer = ByteArray(4096)
        fun copy(count: Long?) {
            var remaining = count
            while (remaining == null || remaining > 0) {
                checkpoint()
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining ?: buffer.size.toLong()).toInt())
                if (read < 0) { if (remaining != null) throw IOException("Incomplete pattern response"); break }
                if (read > SourcePatternSchema.MAX_BYTES - output.size()) throw IOException("Pattern response is too large")
                output.write(buffer, 0, read); if (remaining != null) remaining -= read
            }
        }
        if (transfer == null) copy(expected) else {
            var chunks = 0
            while (true) {
                checkpoint()
                val line = ByteArrayOutputStream()
                while (true) {
                    val character = input.read()
                    if (character < 0 || line.size() >= 64) throw IOException("Invalid pattern chunk")
                    if (character == 13) { if (input.read() != 10) throw IOException("Invalid pattern chunk"); break }
                    if (character == 10) throw IOException("Invalid pattern chunk")
                    line.write(character)
                }
                val count = line.toString("US-ASCII").substringBefore(';').toLongOrNull(16) ?: throw IOException("Invalid pattern chunk")
                if (count < 0 || count > SourcePatternSchema.MAX_BYTES - output.size() || ++chunks > 1024)
                    throw IOException("Pattern response is too large")
                if (count == 0L) break
                copy(count)
                if (input.read() != 13 || input.read() != 10) throw IOException("Invalid pattern chunk ending")
            }
        }
        checkpoint(); return output.toByteArray()
    }
}
