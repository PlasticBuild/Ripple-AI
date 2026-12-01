package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Lumo U2L request encryption: per-request AES-256-GCM turn keys wrapped in an
 * OpenPGP PKESK v3 (RFC 6637 ECDH over Curve25519) + SEIPD v1 envelope for
 * Lumo's published encryption subkey. Proton now rejects plaintext guest
 * requests; only this envelope is admitted. Byte format matches the official
 * web client (openpgp.js) and is verified against the live service.
 */
internal object LumoCrypto {
    private val random = SecureRandom()

    // Lumo "Prod Key 0002" ECDH encryption subkey (Curve25519), from the official clients.
    private val SUBKEY_KEYID = byteArrayOf(0xE7.toByte(), 0xDF.toByte(), 0x12, 0x8A.toByte(), 0x8F.toByte(), 0xC5.toByte(), 0xDE.toByte(), 0x04)
    private val SUBKEY_X = hexBytes("9c1209a05b7a3f19e944024c1f085d097684fa5c1015b2a0c1be8b094156bc76")
    private val SUBKEY_FINGERPRINT = hexBytes("DA656791F790D0A297C79CCEE7DF128A8FC5DE04")

    // RFC 6637 KDF parameters for the Curve25519 ECDH subkey (SHA-256 + AES-128 wrap).
    private val KDF_PARAMS = hexBytes("0A2B0601040197550105011203010807") +
        "Anonymous Sender    ".toByteArray(Charsets.US_ASCII) + SUBKEY_FINGERPRINT

    internal fun hexBytes(value: String): ByteArray =
        ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun aesEcbEncrypt(key: ByteArray, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block)
    }

    /** RFC 3394 AES key wrap. */
    internal fun aesKeyWrap(kek: ByteArray, plaintext: ByteArray): ByteArray {
        require(plaintext.size >= 16 && plaintext.size % 8 == 0)
        val n = plaintext.size / 8
        var a = ByteArray(8) { 0xA6.toByte() }
        val r = Array(n) { plaintext.copyOfRange(it * 8, it * 8 + 8) }
        for (j in 0 until 6) {
            for (i in 0 until n) {
                val b = aesEcbEncrypt(kek, a + r[i])
                val t = (n * j + i + 1).toLong()
                a = b.copyOfRange(0, 8)
                // XOR t into A as a 64-bit big-endian value.
                for (k in 0 until 8) {
                    val shift = 8 * (7 - k)
                    val tb = (t shr shift) and 0xFF
                    a[k] = (a[k].toInt() xor tb.toInt()).toByte()
                }
                r[i] = b.copyOfRange(8, 16)
            }
        }
        return a + r.reduce { acc, bytes -> acc + bytes }
    }

    /**
     * OpenPGP tag-18 CFB: zero IV, full-block feedback, no resynchronization.
     * Callers here always supply a whole number of 16-byte blocks (the SEIPD
     * plaintext is exactly 80 bytes), so partial blocks are rejected outright.
     */
    private fun openPgpCfbEncrypt(key: ByteArray, data: ByteArray): ByteArray {
        require(data.size % 16 == 0)
        val out = ByteArray(data.size)
        var prev = ByteArray(16)
        var offset = 0
        while (offset < data.size) {
            val stream = aesEcbEncrypt(key, prev)
            for (i in 0 until 16) out[offset + i] = (data[offset + i].toInt() xor stream[i].toInt()).toByte()
            prev = out.copyOfRange(offset, offset + 16)
            offset += 16
        }
        return out
    }

    private fun packet(tag: Int, body: ByteArray): ByteArray {
        require(body.size < 8384)
        val header = if (body.size < 192) byteArrayOf((0xC0 or tag).toByte(), body.size.toByte())
        else byteArrayOf((0xC0 or tag).toByte(), ((body.size - 192) / 256 + 192).toByte(), ((body.size - 192) % 256).toByte())
        return header + body
    }

    private fun mpi(data: ByteArray): ByteArray {
        var bits = 0
        for (i in data.indices) {
            val v = data[i].toInt() and 0xFF
            if (v != 0) {
                bits = (data.size - i - 1) * 8 + (8 - (Integer.numberOfLeadingZeros(v) - 24))
                break
            }
        }
        return byteArrayOf((bits shr 8).toByte(), bits.toByte()) + data
    }

    /**
     * Wrap a 32-byte AES-GCM request key for Lumo's subkey. Deterministic seeds
     * exist only for pinned JVM vectors; production always draws fresh randomness.
     */
    internal fun wrapRequestKey(requestKey: ByteArray, ephemeralSeed: ByteArray? = null,
                                sessionSeed: ByteArray? = null, prefixSeed: ByteArray? = null): ByteArray {
        require(requestKey.size == 32)
        val ephemeral = X25519.clamp((ephemeralSeed ?: ByteArray(32).also(random::nextBytes)))
        val ephemeralPublic = X25519.scalarBaseMult(ephemeral)
        val shared = X25519.scalarMult(ephemeral, SUBKEY_X)
        val kek = MessageDigest.getInstance("SHA-256")
            .digest(byteArrayOf(0, 0, 0, 1) + shared + KDF_PARAMS).copyOf(16)

        val sessionKey = sessionSeed ?: ByteArray(32).also(random::nextBytes)
        var checksum = 0
        for (b in sessionKey) checksum = (checksum + (b.toInt() and 0xFF)) % 65536
        var material = byteArrayOf(9) + sessionKey + byteArrayOf((checksum shr 8).toByte(), checksum.toByte())
        val pad = 8 - material.size % 8
        material += ByteArray(pad) { pad.toByte() }
        val wrapped = aesKeyWrap(kek, material)

        val pkeskBody = byteArrayOf(3) + SUBKEY_KEYID + byteArrayOf(18) +
            mpi(byteArrayOf(0x40) + ephemeralPublic) + byteArrayOf(wrapped.size.toByte()) + wrapped
        val pkesk = packet(1, pkeskBody)

        val prefix = prefixSeed ?: ByteArray(16).also(random::nextBytes)
        val prefixFull = prefix + prefix.copyOfRange(14, 16)
        val literal = packet(11, byteArrayOf('b'.code.toByte(), 0, 0, 0, 0, 0) + requestKey)
        val mdc = byteArrayOf(0xD3.toByte(), 0x14) +
            MessageDigest.getInstance("SHA-1").digest(prefixFull + literal + byteArrayOf(0xD3.toByte(), 0x14))
        val seipd = packet(18, byteArrayOf(1) + openPgpCfbEncrypt(sessionKey, prefixFull + literal + mdc))
        return pkesk + seipd
    }

    /** Per-request encryption context: one AES-256-GCM key and its AAD pair. */
    internal class RequestCrypto internal constructor(
        private val key: ByteArray,
        val requestId: String,
    ) {
        constructor() : this(ByteArray(32).also(random::nextBytes), UUID.randomUUID().toString())

        init { require(key.size == 32) }

        private val requestAad = "lumo.request.$requestId.turn".toByteArray(Charsets.UTF_8)
        private val responseAad = "lumo.response.$requestId.chunk".toByteArray(Charsets.UTF_8)

        val requestKeyEnvelope: String get() =
            java.util.Base64.getEncoder().encodeToString(wrapRequestKey(key))

        internal fun encryptBytes(plain: ByteArray, iv: ByteArray): String {
            require(iv.size == 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(requestAad)
            val out = cipher.doFinal(plain)
            return java.util.Base64.getEncoder().encodeToString(iv + out)
        }

        fun encryptBytes(plain: ByteArray): String =
            encryptBytes(plain, ByteArray(12).also(random::nextBytes))

        fun encryptText(text: String): String = encryptBytes(text.toByteArray(Charsets.UTF_8))

        /** Reverse of encryptText; used by tests to verify payload contents. */
        internal fun decryptOwnText(encoded: String): String {
            val raw = java.util.Base64.getDecoder().decode(encoded)
            require(raw.size >= 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            cipher.updateAAD(requestAad)
            return String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }

        fun decryptChunk(encoded: String): String {
            val raw = java.util.Base64.getDecoder().decode(encoded)
            require(raw.size >= 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            cipher.updateAAD(responseAad)
            return String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }
    }

    /** RFC 7748 X25519, TweetNaCl-style field arithmetic. Internal for pinned vectors. */
    internal object X25519 {
        fun clamp(scalar: ByteArray): ByteArray {
            require(scalar.size == 32)
            val out = scalar.copyOf()
            out[0] = (out[0].toInt() and 248).toByte()
            out[31] = (out[31].toInt() and 127 or 64).toByte()
            return out
        }

        fun scalarBaseMult(scalar: ByteArray): ByteArray =
            scalarMult(scalar, byteArrayOf(9) + ByteArray(31))

        fun scalarMult(scalarIn: ByteArray, pointIn: ByteArray): ByteArray {
            require(scalarIn.size == 32 && pointIn.size == 32)
            val z = clamp(scalarIn)
            val x = unpack(pointIn)
            val a = LongArray(16); val b = LongArray(16); val c = LongArray(16); val d = LongArray(16)
            val e = LongArray(16); val f = LongArray(16)
            for (i in 0 until 16) b[i] = x[i]
            a[0] = 1; d[0] = 1
            for (i in 254 downTo 0) {
                val r = (z[i shr 3].toInt() shr (i and 7)) and 1
                select(a, b, r); select(c, d, r)
                add(e, a, c); sub(a, a, c); add(c, b, d); sub(b, b, d)
                square(d, e); square(f, a)
                mul(a, c, a); mul(c, b, e)
                add(e, a, c); sub(a, a, c)
                square(b, a); sub(c, d, f)
                mulConst(a, c)
                add(a, a, d)
                mul(c, c, a); mul(a, d, f); mul(d, b, x)
                square(b, e)
                select(a, b, r); select(c, d, r)
            }
            val cInv = LongArray(16)
            invert(cInv, c)
            mul(a, a, cInv)
            return pack(a)
        }

        private fun carry(o: LongArray) {
            for (i in 0 until 16) {
                o[i] += 1L shl 16
                val c = o[i] shr 16
                if (i < 15) o[i + 1] += c - 1 else o[0] += 38 * (c - 1)
                o[i] -= c shl 16
            }
        }

        private fun select(p: LongArray, q: LongArray, b: Int) {
            val mask = (b - 1).toLong().inv()
            for (i in 0 until 16) {
                val t = mask and (p[i] xor q[i])
                p[i] = p[i] xor t
                q[i] = q[i] xor t
            }
        }

        private fun unpack(n: ByteArray): LongArray {
            val o = LongArray(16)
            for (i in 0 until 16) o[i] = (n[2 * i].toLong() and 0xFF) or ((n[2 * i + 1].toLong() and 0xFF) shl 8)
            o[15] = o[15] and 0x7FFF
            return o
        }

        private fun pack(t: LongArray): ByteArray {
            val m = LongArray(16)
            carry(t); carry(t); carry(t)
            for (j in 0 until 2) {
                m[0] = t[0] - 0xFFED
                for (i in 1 until 15) {
                    m[i] = t[i] - 0xFFFF - ((m[i - 1] shr 16) and 1)
                    m[i - 1] = m[i - 1] and 0xFFFF
                }
                m[15] = t[15] - 0x7FFF - ((m[14] shr 16) and 1)
                val b = ((m[15] shr 16) and 1).toInt()
                m[14] = m[14] and 0xFFFF
                select(t, m, 1 - b)
            }
            val o = ByteArray(32)
            for (i in 0 until 16) {
                o[2 * i] = (t[i] and 0xFF).toByte()
                o[2 * i + 1] = (t[i] shr 8).toByte()
            }
            return o
        }

        private fun add(o: LongArray, a: LongArray, b: LongArray) { for (i in 0 until 16) o[i] = a[i] + b[i] }
        private fun sub(o: LongArray, a: LongArray, b: LongArray) { for (i in 0 until 16) o[i] = a[i] - b[i] }

        private fun mul(o: LongArray, a: LongArray, b: LongArray) {
            val t = LongArray(31)
            for (i in 0 until 16) for (j in 0 until 16) t[i + j] += a[i] * b[j]
            for (i in 0 until 15) t[i] += 38 * t[i + 16]
            for (i in 0 until 16) o[i] = t[i]
            carry(o); carry(o)
        }

        private fun square(o: LongArray, a: LongArray) = mul(o, a, a)

        private fun mulConst(o: LongArray, a: LongArray) {
            for (i in 0 until 16) o[i] = a[i] * 121665L
            carry(o); carry(o)
        }

        private fun invert(o: LongArray, input: LongArray) {
            val c = input.copyOf()
            for (a in 253 downTo 0) {
                square(c, c)
                if (a != 2 && a != 4) mul(c, c, input)
            }
            for (i in 0 until 16) o[i] = c[i]
        }
    }
}
