package com.plasticbuild.ripple

import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.IOException

/** A separate FD-only preparation lane. No chat, prompts, images or model paths cross IPC. */
internal object DirectOrcaProtocol {
    const val HELLO = 1
    const val READY = 2
    const val CONVERT = 3
    const val CANCEL = 4
    const val RESULT = 5
    const val CLOSE = 6
    const val OK = 0
    const val FAILED = 1
    const val STOPPED = 2
    const val DEADLINE = 3
    const val VERSION = 2
    const val MAX_TOTAL_MS = 1_800_000L
    const val CLEANUP_RESERVE_MS = 5_000L
    const val MAX_RESULT = 8192
    val PINS = DirectOrcaPreparation.Pins(DirectOrcaPreparation.ORIGINAL,
        DirectOrcaPreparation.Identity(7_129_345_728L, "c9033a9d0e14e2e27ee346d50513930a512a0691a22696a7a303296a4d985194"))

    fun envelope(epoch: Long, id: Long, nonce: String) = Bundle().apply {
        require(epoch > 0 && id > 0 && nonce.matches(Regex("[a-f0-9]{32}")))
        putInt("version", VERSION); putLong("epoch", epoch); putLong("id", id); putString("nonce", nonce)
    }
    fun matches(data: Bundle, epoch: Long, id: Long, nonce: String): Boolean =
        data.get("version") == VERSION && data.get("epoch") == epoch && data.get("id") == id && data.get("nonce") == nonce
    fun fields(data: Bundle, extra: Set<String>): Boolean = data.keySet() == setOf("version", "epoch", "id", "nonce") + extra
    @Suppress("DEPRECATION")
    fun descriptor(data: Bundle, key: String): ParcelFileDescriptor =
        (data.getParcelable<ParcelFileDescriptor>(key) ?: throw IOException("Missing preparation descriptor"))
    fun closeReceived(data: Bundle) {
        for (key in arrayOf("source", "target")) try { descriptor(data, key).close() } catch (_: Exception) { }
    }
}
