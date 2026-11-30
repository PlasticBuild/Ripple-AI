package com.plasticbuild.ripple

import android.content.Context
import java.io.IOException
import java.math.BigDecimal
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Closed byte operations on passed original attachments. No paths, uploads or archive/document rewriting. */
internal object AssistantFileUtilities {
    const val NAME = "Local file tools"
    const val MAX_RANDOM_BYTES = 1024 * 1024
    private const val MAX_TOTAL_BYTES = 24L * 1024 * 1024
    private const val MIME = "application/octet-stream"
    enum class Operation { SPLIT_PARTS, SPLIT_BYTES, JOIN, BASE64_ENCODE, BASE64_DECODE, RANDOM_BINARY }
    data class Plan(val operation: Operation, val amount: Int = 0, val rawBytes: Boolean = false)
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val message: String) : Decision
        data class Run(val plan: Plan, val description: String) : Decision
    }

    private val polite = Regex("^(?:(?:please|can you|could you|would you|help me(?: to)?)\\s+)+", RegexOption.IGNORE_CASE)
    private const val ref = "(?:(?:this|these|the|my|attached|selected|original|binary|raw|base64|pdf|image|photo|picture|archive|zip)\\s+)*(?:files?|file parts?|parts?)"
    private const val size = "(\\d+(?:\\.\\d+)?)\\s*(bytes?|b|kb|kib|mb|mib)"

    fun generatesFile(text: String): Boolean = (decide(text, emptyList()) as? Decision.Run)?.plan?.operation == Operation.RANDOM_BINARY

    fun decide(text: String, sources: List<LumoAttachment>): Decision {
        val command = polite.replaceFirst(text.trim().trimEnd('.', '!', '?'), "").lowercase(Locale.ROOT)
        if (command.length !in 1..600 || command.any { it in "\r\n`;:\"“”/\\" } ||
            Regex("\\b(?:don't|do not|never|pretend|if|unless|then|except|instead)\\b").containsMatchIn(command)) return Decision.None
        fun match(pattern: String) = Regex(pattern).matchEntire(command)
        val raw = Regex("\\b(?:binary|raw|bytes?)\\b").containsMatchIn(command)
        if (!raw && "base64" !in command && Regex("\\b(?:pdfs?|pages?|images?|photos?|pictures?|archives?|zip)\\b").containsMatchIn(command))
            return Decision.None // Preserve the existing page, image and archive routes.
        fun run(plan: Plan): Decision {
            validationError(plan, sources)?.let { return Decision.Clarify(it) }
            return Decision.Run(plan, when (plan.operation) {
                Operation.SPLIT_PARTS -> "Split original bytes into ${plan.amount} ordered file parts; each part is an incomplete binary file."
                Operation.SPLIT_BYTES -> "Split original bytes into ordered chunks of at most ${plan.amount} bytes; each chunk is an incomplete binary file."
                Operation.JOIN -> "Concatenate original file bytes in the supplied attachment order. This does not merge PDF pages, documents or archive contents."
                Operation.BASE64_ENCODE -> "Encode original file bytes as a Base64 text file on this device."
                Operation.BASE64_DECODE -> "Decode a strict Base64 text file to original binary bytes on this device."
                Operation.RANDOM_BINARY -> "Generate a new ${plan.amount}-byte random binary file on this device."
            })
        }
        match("split $ref into (\\d+) parts?(?: by bytes)?")?.let {
            val count = it.groupValues[1].toIntOrNull() ?: return Decision.Clarify("Split one file into two to six nonempty parts.")
            return run(Plan(Operation.SPLIT_PARTS, count, raw))
        }
        match("split $ref by bytes (\\d+)")?.let {
            val bytes = it.groupValues[1].toIntOrNull() ?: return Decision.Clarify("Choose a byte chunk size from 1 to 12 MB, yielding two to six parts.")
            return run(Plan(Operation.SPLIT_BYTES, bytes, true))
        }
        match("split $ref (?:into|by) $size(?: (?:parts|chunks))?")?.let {
            val bytes = byteSize(it.groupValues[1], it.groupValues[2]) ?: return Decision.Clarify("Choose a whole byte size up to 12 MB. KB/MB use 1000; KiB/MiB use 1024.")
            return run(Plan(Operation.SPLIT_BYTES, bytes, true))
        }
        match("(?:join|concatenate) $ref in (?:the supplied |attachment |supplied )?order")?.let {
            return run(Plan(Operation.JOIN, rawBytes = raw))
        }
        match("(?:base64 encode $ref|encode $ref (?:as|to|in) base64)")?.let {
            return run(Plan(Operation.BASE64_ENCODE, rawBytes = true))
        }
        match("(?:base64 decode $ref|decode $ref(?: from base64)?)")?.takeIf { "base64" in command }?.let {
            return run(Plan(Operation.BASE64_DECODE, rawBytes = true))
        }
        match("(?:generate|create|make) (?:a )?random binary file (?:of )?$size")?.let {
            val bytes = byteSize(it.groupValues[1], it.groupValues[2]) ?: return Decision.Clarify("Choose a random binary file size from 1 byte to 1 MiB.")
            return run(Plan(Operation.RANDOM_BINARY, bytes, true))
        }
        return if (Regex("^(?:split|join|concatenate|base64 encode|base64 decode|encode|decode)\\b").containsMatchIn(command) &&
            Regex("\\b(?:files?|parts?)\\b").containsMatchIn(command))
            Decision.Clarify("Specify one byte operation: split this binary file into 3 parts; split this file by bytes 1024; join these binary files in order; base64 encode this file; or decode this Base64 file. PDF pages and archive contents use their own tools.")
        else Decision.None
    }

    private fun byteSize(value: String, unit: String): Int? = try {
        val multiplier = when (unit) { "kb" -> 1_000; "kib" -> 1_024; "mb" -> 1_000_000; "mib" -> 1_048_576; else -> 1 }
        BigDecimal(value).multiply(BigDecimal(multiplier)).intValueExact().takeIf { it in 1..LumoAttachments.MAX_FILE_BYTES }
    } catch (_: ArithmeticException) { null }

    internal fun valid(plan: Plan): Boolean = when (plan.operation) {
        Operation.SPLIT_PARTS -> plan.amount in 2..6
        Operation.SPLIT_BYTES -> plan.amount in 1..LumoAttachments.MAX_FILE_BYTES
        Operation.JOIN, Operation.BASE64_ENCODE, Operation.BASE64_DECODE -> plan.amount == 0
        Operation.RANDOM_BINARY -> plan.amount in 1..MAX_RANDOM_BYTES
    }

    private fun originalSize(source: LumoAttachment): Int? = source.document?.size ?: source.pdf?.size
    private fun validationError(plan: Plan, sources: List<LumoAttachment>): String? {
        if (!valid(plan)) return "These file settings exceed the supported limits: two to six parts, 12 MB per file, or 1 MiB for random binary generation."
        if (plan.operation == Operation.RANDOM_BINARY)
            return if (sources.isEmpty()) null else "Generate a random file in a turn without attachments, so no supplied file is silently ignored."
        if (sources.isEmpty() || sources.size > 6 || sources.any { originalSize(it) == null })
            return "Attach up to six original files. Text previews and photo thumbnails cannot substitute for original file bytes."
        val sizes = sources.map { originalSize(it)!! }
        if (sizes.any { it !in 0..LumoAttachments.MAX_FILE_BYTES } || sizes.sumOf { it.toLong() } > MAX_TOTAL_BYTES)
            return "Choose original files up to 12 MB each and 24 MB in total."
        if (plan.operation != Operation.JOIN && sources.size != 1) return "Attach exactly one original file for this operation."
        val ambiguous = sources.any { it.pdf != null || it.document?.mime?.let { mime ->
            mime.startsWith("image/") || mime == "application/x-ripple-image" || mime.contains("zip") || mime.contains("rar") || mime.contains("tar")
        } == true }
        if (plan.operation in setOf(Operation.SPLIT_PARTS, Operation.SPLIT_BYTES, Operation.JOIN) && ambiguous && !plan.rawBytes)
            return "For raw byte splitting or concatenation, explicitly say binary file or by bytes. This does not split PDF pages, tile images, or merge archive contents."
        when (plan.operation) {
            Operation.SPLIT_PARTS -> if (sizes.single() < plan.amount) return "Each part must contain at least one byte. Choose fewer parts or a larger original."
            Operation.SPLIT_BYTES -> {
                val count = (sizes.single().toLong() + plan.amount - 1) / plan.amount
                if (count !in 2L..6L) return "Choose a smaller or larger chunk size that creates two to six nonempty parts."
            }
            Operation.JOIN -> if (sources.size < 2 || sizes.sumOf { it.toLong() } > LumoAttachments.MAX_FILE_BYTES)
                return "Join two to six files in attachment order, producing a file no larger than 12 MB."
            Operation.BASE64_ENCODE -> if ((sizes.single().toLong() + 2L) / 3L * 4L > LumoAttachments.MAX_FILE_BYTES)
                return "Base64 expands file size. Choose an original up to 9 MiB so its encoded text stays within 12 MB."
            else -> Unit
        }
        return null
    }

    suspend fun execute(context: Context, plan: Plan, sources: List<LumoAttachment>): List<LumoAttachment> = withContext(Dispatchers.Default) {
        val originals = sources.toList()
        suspend fun guard() {
            currentCoroutineContext().ensureActive()
            if (!LocalUtilitySettings.enabled(context)) throw IOException("Local utility tools are off. Enable them in Settings → AI tools to run this file operation.")
        }
        guard()
        validationError(plan, originals)?.let { throw IOException(it) }
        data class Output(val name: String, val bytes: ByteArray, val mime: String = MIME)
        val staged = mutableListOf<Output>()
        val attachments = mutableListOf<LumoAttachment>()
        fun original(source: LumoAttachment): ByteArray = source.document?.bytes ?: source.pdf?.bytes
            ?: throw IOException("The original file bytes are unavailable.")
        suspend fun copy(from: ByteArray, start: Int, until: Int, into: ByteArray, offset: Int = 0) {
            var position = start
            while (position < until) {
                guard()
                val end = minOf(position + 64 * 1024, until)
                from.copyInto(into, offset + position - start, position, end)
                position = end
            }
        }
        try {
            when (plan.operation) {
                Operation.SPLIT_PARTS, Operation.SPLIT_BYTES -> {
                    val data = original(originals.single())
                    try {
                        val count = if (plan.operation == Operation.SPLIT_PARTS) plan.amount else (data.size + plan.amount - 1) / plan.amount
                        var position = 0
                        for (index in 0 until count) {
                            guard()
                            val length = if (plan.operation == Operation.SPLIT_BYTES) minOf(plan.amount, data.size - position)
                                else data.size / count + if (index < data.size % count) 1 else 0
                            val bytes = ByteArray(length)
                            // Own the buffer before a cancellable copy so finally always clears it.
                            staged += Output("${safeName(originals.single().name)}.part-${(index + 1).toString().padStart(2, '0')}-of-${count.toString().padStart(2, '0')}.part", bytes)
                            copy(data, position, position + length, bytes)
                            position += length
                        }
                    } finally { data.fill(0) }
                }
                Operation.JOIN -> {
                    val joined = ByteArray(originals.sumOf { originalSize(it)!! })
                    staged += Output("joined-${safeName(originals.first().name)}.bin", joined)
                    var offset = 0
                    for (source in originals) {
                        val data = original(source)
                        try { copy(data, 0, data.size, joined, offset); offset += data.size }
                        finally { data.fill(0) }
                    }
                }
                Operation.BASE64_ENCODE -> {
                    val data = original(originals.single())
                    try {
                        guard()
                        staged += Output("${safeName(originals.single().name)}.base64.txt", Base64.getEncoder().encode(data), "text/plain")
                    } finally { data.fill(0) }
                }
                Operation.BASE64_DECODE -> {
                    val data = original(originals.single())
                    try {
                        val normalized = StringBuilder(data.size)
                        for (index in data.indices) {
                            if (index % (64 * 1024) == 0) guard()
                            val byte = data[index].toInt() and 255
                            if (byte == 9 || byte == 10 || byte == 13 || byte == 32) continue
                            if (byte !in 33..126) throw IOException("This is not a strict Base64 text file.")
                            normalized.append(byte.toChar())
                        }
                        val value = normalized.toString()
                        if (value.length % 4 != 0 || !Regex("[A-Za-z0-9+/]*={0,2}").matches(value))
                            throw IOException("This is not a strict padded Base64 text file.")
                        val bytes = try { Base64.getDecoder().decode(value) }
                        catch (_: IllegalArgumentException) { throw IOException("This Base64 file could not be decoded.") }
                        staged += Output("${safeName(originals.single().name)}.decoded.bin", bytes)
                        if (bytes.size > LumoAttachments.MAX_FILE_BYTES || Base64.getEncoder().encodeToString(bytes) != value)
                            throw IOException("This Base64 file has invalid padding or exceeds the output limit.")
                    } finally { data.fill(0) }
                }
                Operation.RANDOM_BINARY -> {
                    val bytes = ByteArray(plan.amount)
                    staged += Output("random-${plan.amount}-bytes.bin", bytes)
                    SecureRandom().nextBytes(bytes)
                }
            }
            guard()
            if (staged.size > 6 || staged.any { it.bytes.size > LumoAttachments.MAX_FILE_BYTES } || staged.sumOf { it.bytes.size.toLong() } > MAX_TOTAL_BYTES)
                throw IOException("The resulting files exceed the chat's six-file or 24 MB limit.")
            for (output in staged) {
                guard()
                attachments += LumoAttachment(output.name, document = LumoDocument.fromBytes(output.bytes, output.mime))
            }
            guard()
            attachments.toList()
        } catch (failure: Throwable) {
            attachments.forEach { it.discard() }; attachments.clear()
            throw failure
        } finally { staged.forEach { it.bytes.fill(0) }; staged.clear() }
    }

    private fun safeName(name: String) = name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").take(100).trim('.', ' ').ifBlank { "file" }
}
