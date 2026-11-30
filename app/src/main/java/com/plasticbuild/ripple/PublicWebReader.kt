package com.plasticbuild.ripple

import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class PublicWebDocument(val url: String, val status: Int, val body: String, val contentType: String)
internal data class PublicWebBytes(val url: String, val status: Int, val bytes: ByteArray, val contentType: String)

/** Read-only public HTTPS. The checked DNS address is the address connected to;
 * redirects repeat the checks. Default TLS trust and hostname checks stay on.
 * No cookies, credentials, referrer, scripts, local hosts, or alternate ports.
 */
internal object PublicWebReader {
    const val MAX_BYTES = 1024 * 1024
    const val MAX_TEXT = 6000
    const val MAX_REDIRECTS = 2
    const val MAX_IMAGE_BYTES = 512 * 1024
    private val redirects = setOf(301, 302, 303, 307, 308)
    private val dns = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        { task -> Thread(task, "ripple-public-dns").apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }
    private val challenges = Regex("anomaly\\.js|challenge-form|g-recaptcha|h-captcha|verify you are human|unusual traffic|before you continue to google|/sorry/", RegexOption.IGNORE_CASE)

    fun challenge(body: String) = challenges.containsMatchIn(body)
    fun requiresJavascript(body: String) = Regex("/httpservice/retry/enablejs|enable javascript to (?:continue|use)|javascript is required", RegexOption.IGNORE_CASE).containsMatchIn(body)

    fun failureReason(error: Exception): String = when {
        error.message == OnlineRequestGuard.BLOCKED_MESSAGE -> "known telemetry endpoint blocked"
        error is SocketTimeoutException -> "connection timed out"
        error is SSLException -> "TLS connection unavailable"
        error.message == "Page DNS is not public" -> "nonpublic address blocked"
        error.message == "Page DNS is busy" -> "DNS busy; retry"
        error.message == "Page excluded by research filters" -> "page or redirect excluded by research filters"
        error.message?.contains("too large") == true -> "response too large"
        error.message == "Page is not readable text" -> "unsupported page content"
        error.message == "Unsupported page encoding" -> "unsupported page encoding"
        error.message?.contains("redirect") == true -> "unsafe or excessive redirect"
        else -> "network unavailable"
    }

    private suspend fun resolve(host: String): List<InetAddress> = suspendCancellableCoroutine { continuation ->
        try {
            val future = dns.submit {
                try { val found = InetAddress.getAllByName(host).toList(); if (continuation.isActive) continuation.resume(found) }
                catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
            }
            continuation.invokeOnCancellation { future.cancel(true); dns.remove(future as Runnable) }
        } catch (_: java.util.concurrent.RejectedExecutionException) { continuation.resumeWithException(IOException("Page DNS is busy")) }
    }

    fun safeUrl(raw: String): String? {
        if (raw.length !in 1..2048 || raw.any { it.isISOControl() || it.isWhitespace() } || '\\' in raw) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]") ?: return null
        if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.port !in setOf(-1, 443) ||
            host.isBlank() || host.endsWith('.') || host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".home") ||
            (!host.contains('.') && !host.contains(':'))) return null
        // Numeric literals are checked without allowing abbreviated IPv4 forms.
        if (host.all { it.isDigit() || it == '.' } && (host.split('.').size != 4 ||
                host.split('.').any { it.length > 1 && it.startsWith('0') || (it.toIntOrNull() ?: -1) !in 0..255 })) return null
        if ((host.all { it.isDigit() || it == '.' } || ':' in host) &&
            runCatching { InetAddress.getByName(host) }.getOrNull()?.let(::publicAddress) != true) return null
        return uri.toASCIIString().substringBefore('#')
    }

    fun redirectUrl(current: String, location: String): String? =
        runCatching { URI(current).resolve(location).toString() }.getOrNull()?.let(::safeUrl)

    internal fun sameOrigin(first: String, second: String): Boolean {
        val a = safeUrl(first)?.let(::URI) ?: return false
        val b = safeUrl(second)?.let(::URI) ?: return false
        return a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) &&
            (if (a.port == -1) 443 else a.port) == (if (b.port == -1) 443 else b.port)
    }
    internal fun sameOriginRedirectUrl(current: String, location: String): String? =
        redirectUrl(current, location)?.takeIf { sameOrigin(current, it) }

    fun publicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val b = address.address.map { it.toInt() and 255 }
        if (b.size == 4) {
            val a = b[0]; val c = b[1]; val d = b[2]
            return !(a == 0 || a == 10 || a == 127 || a >= 224 ||
                a == 100 && c in 64..127 || a == 169 && c == 254 || a == 172 && c in 16..31 ||
                a == 192 && (c == 168 || c == 0 && d in setOf(0, 2) || c == 88 && d == 99) ||
                a == 198 && (c in 18..19 || c == 51 && d == 100) || a == 203 && c == 0 && d == 113)
        }
        if (b.size != 16 || b[0] !in 0x20..0x3f) return false
        // Exclude documentation and IPv4 transition/tunnelling prefixes.
        return !(b[0] == 0x20 && b[1] == 0x01 && (b[2] < 2 || b[2] == 0x0d && b[3] == 0xb8) ||
            b[0] == 0x20 && b[1] == 0x02 || b[0] == 0x3f && b[1] == 0xff && b[2] < 16)
    }

    fun checkedAddresses(addresses: List<InetAddress>): List<InetAddress> {
        if (addresses.isEmpty() || addresses.size > 16 || addresses.any { !publicAddress(it) })
            throw IOException("Page DNS is not public")
        return addresses.distinctBy { it.hostAddress }
    }

    suspend fun fetch(url: String, allowed: () -> Boolean = { true }): PublicWebDocument =
        document(fetchBytes(url, allowed, "text"))

    /** Check every redirect destination before DNS or a connection, not only the returned URL. */
    internal suspend fun fetchFiltered(url: String, allowed: () -> Boolean, urlAllowed: (String) -> Boolean): PublicWebDocument =
        document(fetchBytes(url, allowed, "text", urlAllowed = urlAllowed))

    /** Same pinned public HTTPS transport; JSON is parsed as data and never executed. */
    internal suspend fun fetchJson(url: String, allowed: () -> Boolean = { true }): PublicWebDocument =
        document(fetchBytes(url, allowed, "json"))

    /** A configured search query must not be redirected to another recipient. All existing DNS/TLS checks remain. */
    internal suspend fun fetchSameOriginJson(url: String, allowed: () -> Boolean = { true }): PublicWebDocument =
        document(fetchBytes(url, allowed, "json", sameOriginRedirects = true))

    /** DuckDuckGo's image endpoint can return a bounded JSON challenge with HTTP 202.
     * Preserve that response for classification; this grants no challenge bypass or cookies. */
    internal suspend fun fetchDuckImageJson(url: String, allowed: () -> Boolean = { true }): PublicWebDocument =
        document(fetchBytes(url, allowed, "json", duckImageAcceptedBody = true))

    /** No image request can use account cookies, private DNS, alternate ports or unsafe redirects. */
    internal suspend fun fetchImage(url: String, allowed: () -> Boolean = { true }): PublicWebBytes =
        fetchBytes(url, allowed, "image")

    private fun document(raw: PublicWebBytes): PublicWebDocument {
        val charset = Regex("charset=[\"']?([^;\\s\"']+)", RegexOption.IGNORE_CASE).find(raw.contentType)?.groupValues?.get(1)
            ?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        return PublicWebDocument(raw.url, raw.status, raw.bytes.toString(charset), raw.contentType)
    }

    private suspend fun fetchBytes(url: String, allowed: () -> Boolean, kind: String,
        duckImageAcceptedBody: Boolean = false, sameOriginRedirects: Boolean = false,
        urlAllowed: (String) -> Boolean = { true }): PublicWebBytes = withContext(Dispatchers.IO) {
        coroutineScope {
            val active = AtomicReference<Socket?>()
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { active.get()?.close() } }
            }
            fun checkpoint() {
                ensureActive()
                if (!allowed()) throw CancellationException("Online source settings changed")
            }
            try {
                var current = safeUrl(url) ?: throw IOException("Page URL is not public HTTPS")
                repeat(MAX_REDIRECTS + 1) { hop ->
                    checkpoint()
                    if (!urlAllowed(current)) throw IOException("Page excluded by research filters")
                    OnlineRequestGuard.requireAllowed(current)
                    val uri = URI(current)
                    val host = uri.host.removePrefix("[").removeSuffix("]")
                    val addresses = checkedAddresses(resolve(host))
                    checkpoint()
                    // Pin the connection to one of the addresses just checked;
                    // never re-resolve the URL through another HTTP client.
                    var connected: Socket? = null
                    var connectFailure: IOException? = null
                    for (address in addresses.sortedBy { it.address.size }.take(2)) {
                        checkpoint()
                        val candidate = Socket(); active.set(candidate)
                        try { candidate.connect(InetSocketAddress(address, 443), 1500); connected = candidate; break }
                        catch (failure: IOException) { candidate.close(); connectFailure = failure }
                    }
                    val socket = connected ?: throw (connectFailure ?: IOException("Page connection failed"))
                    checkpoint()
                    val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, 443, true) as SSLSocket
                    active.set(tls); tls.soTimeout = 3000
                    tls.sslParameters = tls.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                        if (':' !in host && !host.all { it.isDigit() || it == '.' }) serverNames = listOf(SNIHostName(host))
                    }
                    tls.startHandshake(); checkpoint()
                    val path = uri.rawPath.ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
                    val accept = when (kind) { "image" -> "image/jpeg,image/png,image/webp"; "json" -> "application/json,text/javascript;q=0.9"; else -> "text/html,text/plain;q=0.9" }
                    OnlineRequestGuard.requireAllowed(current)
                    tls.outputStream.write(("GET $path HTTP/1.1\r\nHost: ${uri.host}\r\nAccept: $accept\r\n" +
                        "Accept-Encoding: identity\r\nUser-Agent: Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/145.0.0.0 Mobile Safari/537.36\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    tls.outputStream.flush()
                    val input = tls.inputStream.buffered()
                    val head = PublicHttpHeaders.read(input, ::checkpoint)
                    val status = head.status
                    val headers = head.headers
                    if (status in redirects) {
                        tls.close(); active.set(null)
                        if (hop == MAX_REDIRECTS) throw IOException("Too many page redirects")
                        current = (if (sameOriginRedirects) sameOriginRedirectUrl(current, headers["location"].orEmpty())
                            else redirectUrl(current, headers["location"].orEmpty()))
                            ?: throw IOException("Page redirect is not permitted public HTTPS")
                        return@repeat
                    }
                    val response = responseBytes(current, head, input, kind, duckImageAcceptedBody, ::checkpoint)
                    tls.close(); active.set(null); checkpoint()
                    return@coroutineScope response
                }
                throw IOException("Too many page redirects")
            } finally { cancellation.cancel(); runCatching { active.getAndSet(null)?.close() } }
        }
    }

    /** Shared by the real pinned transport and status/framing regressions. Non-200 bodies stay
     * unread except an explicitly requested JSON 202 from the exact DuckDuckGo image endpoint. */
    internal fun responseBytes(url: String, head: PublicHttpHead, input: InputStream, kind: String,
                               duckImageAcceptedBody: Boolean = false, checkpoint: () -> Unit = {}): PublicWebBytes {
        checkpoint()
        val headers = head.headers
        val type = headers["content-type"].orEmpty()
        val acceptedImageJson = head.status == 202 && duckImageAcceptedBody && kind == "json" &&
            runCatching { URI(url) }.getOrNull()?.let { uri ->
                uri.scheme.equals("https", true) && uri.host.equals("duckduckgo.com", true) &&
                    uri.port in setOf(-1, 443) && uri.rawUserInfo == null && uri.rawPath == "/i.js"
            } == true
        if (head.status != 200 && !acceptedImageJson) return PublicWebBytes(url, head.status, byteArrayOf(), type)
        if (headers["content-encoding"].orEmpty().let { it.isNotBlank() && !it.equals("identity", true) })
            throw IOException("Unsupported page encoding")
        val supported = when (kind) {
            "image" -> type.substringBefore(';').lowercase(Locale.ROOT) in setOf("image/jpeg", "image/png", "image/webp")
            "json" -> type.substringBefore(';').lowercase(Locale.ROOT) in setOf("application/json", "text/plain", "text/javascript", "application/javascript", "application/x-javascript")
            else -> type.startsWith("text/html", true) || type.startsWith("text/plain", true) || type.startsWith("application/xhtml+xml", true)
        }
        if (!supported) throw IOException("Page is not readable text")
        val bytes = readBody(input, headers["content-length"], headers["transfer-encoding"],
            if (kind == "image") MAX_IMAGE_BYTES else MAX_BYTES, checkpoint)
        checkpoint()
        return PublicWebBytes(url, head.status, bytes, type)
    }

    internal fun readBody(input: InputStream, length: String?, transfer: String?, checkpoint: () -> Unit = {}): ByteArray =
        readBody(input, length, transfer, MAX_BYTES, checkpoint)

    internal fun readBody(input: InputStream, length: String?, transfer: String?, maximumBytes: Int, checkpoint: () -> Unit = {}): ByteArray {
        require(maximumBytes in 1..MAX_BYTES)
        if (length != null && transfer != null) throw IOException("Ambiguous page length")
        val expected = length?.toLongOrNull()
        if (length != null && (expected == null || expected < 0 || expected > maximumBytes)) throw IOException("Page body too large or invalid")
        if (transfer != null && !transfer.equals("chunked", true)) throw IOException("Unsupported page transfer")
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        fun copy(count: Long?) {
            var remaining = count
            while (remaining == null || remaining > 0) {
                checkpoint()
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining ?: buffer.size.toLong()).toInt())
                if (n < 0) { if (remaining != null) throw IOException("Incomplete page body"); break }
                if (n > maximumBytes - output.size()) throw IOException("Page body too large")
                output.write(buffer, 0, n); if (remaining != null) remaining -= n
            }
        }
        if (transfer == null) copy(expected) else {
            var chunks = 0
            while (true) {
                checkpoint()
                val line = ByteArrayOutputStream()
                while (true) {
                    val c = input.read(); if (c < 0 || line.size() > 64) throw IOException("Invalid page chunk")
                    if (c == 10) break; line.write(c)
                }
                val count = line.toString("US-ASCII").trim().substringBefore(';').toLongOrNull(16) ?: throw IOException("Invalid page chunk")
                if (count < 0 || count > maximumBytes - output.size() || ++chunks > 16384) throw IOException("Page body too large")
                if (count == 0L) break
                copy(count)
                if (input.read() != 13 || input.read() != 10) throw IOException("Invalid page chunk ending")
            }
        }
        checkpoint(); return output.toByteArray()
    }

    fun text(document: PublicWebDocument, checkpoint: () -> Unit = {}): String {
        checkpoint()
        if (document.status != 200 || document.body.length > MAX_BYTES || challenge(document.body) || requiresJavascript(document.body)) return ""
        if (document.contentType.startsWith("text/plain", true)) return BoundedHtml.plain(document.body, MAX_TEXT, checkpoint)
        return BoundedHtml.text(document.body, MAX_TEXT, checkpoint)
    }
}
