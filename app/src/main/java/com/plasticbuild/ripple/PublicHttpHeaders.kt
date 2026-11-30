package com.plasticbuild.ripple

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

internal data class PublicHttpHead(val status: Int, val headers: Map<String, String>)

/** Reads only response headers, with one byte budget shared by all interim responses. */
internal object PublicHttpHeaders {
    private const val MAX_BYTES = 16 * 1024
    private const val MAX_INTERIM = 3
    private val interimStatuses = setOf(100, 102, 103)
    private val criticalHeaders = setOf("content-length", "transfer-encoding", "location", "content-type", "content-encoding")
    private val statusPattern = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})(?: [^\\r\\n]*)?")

    fun read(input: InputStream, checkpoint: () -> Unit = {}): PublicHttpHead {
        var bytes = 0
        var interim = 0
        fun line(): String {
            val out = ByteArrayOutputStream()
            while (true) {
                checkpoint()
                if (bytes == MAX_BYTES) throw IOException("Page headers too large")
                val c = input.read()
                if (c < 0) throw IOException("Incomplete page response")
                bytes++
                if (c == 10) return out.toString("ISO-8859-1").removeSuffix("\r")
                out.write(c)
            }
        }
        while (true) {
            val match = statusPattern.matchEntire(line()) ?: throw IOException("Invalid page response")
            val status = match.groupValues[1].toInt()
            if (status < 200 && status !in interimStatuses) throw IOException("Unsupported interim page response")
            if (status < 200 && ++interim > MAX_INTERIM) throw IOException("Too many interim page responses")
            val headers = linkedMapOf<String, String>()
            while (true) {
                val h = line()
                if (h.isEmpty()) break
                val colon = h.indexOf(':')
                if (colon <= 0 || !h.substring(0, colon).all(::headerNameCharacter))
                    throw IOException("Invalid page headers")
                val name = h.substring(0, colon).lowercase(Locale.ROOT)
                if (name in headers && name in criticalHeaders) throw IOException("Ambiguous page headers")
                if (name != "set-cookie") headers[name] = h.substring(colon + 1).trim()
            }
            if (status >= 200) {
                checkpoint()
                return PublicHttpHead(status, headers)
            }
        }
    }

    private fun headerNameCharacter(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#$%&'*+-.^_`|~"
}
