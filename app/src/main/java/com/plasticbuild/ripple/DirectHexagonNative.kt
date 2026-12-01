package com.plasticbuild.ripple

import androidx.annotation.Keep

/** Separate JNI ABI; initialize only after the private worker verifies the runtime and DSP search path. */
@Keep
internal object DirectHexagonNative {
    init { System.loadLibrary("ripple_direct_hexagon"); check(abiVersion() == 1) }
    external fun abiVersion(): Int
    external fun info(): ByteArray
    external fun open(id: Long, config: ByteArray): Long
    external fun generate(handle: Long, id: Long, request: ByteArray, images: Array<ByteArray>, sink: DirectHexagonTokenSink): ByteArray
    external fun cancel(id: Long): Boolean
    external fun close(handle: Long): Boolean
}

@Keep
internal class DirectHexagonTokenSink(private val receive: (Long, Int, ByteArray) -> Boolean) {
    @Keep fun onToken(id: Long, channel: Int, bytes: ByteArray): Boolean = receive(id, channel, bytes)
}
