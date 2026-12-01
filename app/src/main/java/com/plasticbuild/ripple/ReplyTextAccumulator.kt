package com.plasticbuild.ripple

/**
 * Request-confined append-only text. Reuses the latest immutable snapshot when
 * metadata or terminal events did not add text; publication timing is caller-owned.
 */
internal class ReplyTextAccumulator {
    private val content = StringBuilder()
    private var snapshotLength = 0
    private var snapshotText = ""
    val length: Int get() = content.length

    fun isEmpty(): Boolean = content.isEmpty()
    fun isBlank(): Boolean = content.isBlank()

    fun append(value: String) {
        content.append(value)
    }

    fun snapshot(): String {
        if (snapshotLength != content.length) {
            snapshotText = content.toString()
            snapshotLength = content.length
        }
        return snapshotText
    }
}
