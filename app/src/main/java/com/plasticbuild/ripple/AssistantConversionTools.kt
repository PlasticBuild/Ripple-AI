package com.plasticbuild.ripple

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/** Only the latest explicit request selects a conversion. File text and prior replies are never instructions. */
internal object AssistantConversionTools {
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val message: String) : Decision
        data class Run(val plan: AssistantPdfPlan, val description: String) : Decision
    }
    private val polite = Regex("^(?:(?:please|can you|could you|would you|help me(?: to)?)\\s+)+", RegexOption.IGNORE_CASE)
    private val action = Regex("^(?:convert|turn|export|save|make)\\b", RegexOption.IGNORE_CASE)
    private val rejected = Regex("^(?:do not|don't|never|pretend|example|if|when|what|why|how|tell me|explain)\\b|(?:https?|content|file|intent):|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val targetPattern = Regex("\\b(?:to|into|as)\\s+(?:an?\\s+)?\\.?([a-z0-9][a-z0-9-]{0,19})\\b", RegexOption.IGNORE_CASE)
    private val aliases = mapOf("word" to "docx", "markdown" to "md", "wave" to "wav", "mpeg-4" to "mp4", "jpeg" to "jpg", "tif" to "tiff")
    private val assignment = Regex("""(?<![\p{L}\p{N}_])([A-Za-z][A-Za-z0-9_-]*)\s*=\s*(?:"([^"\r\n]*)"|'([^'\r\n]*)'|([^\s,]+))""")
    private val flags = setOf("metadata", "transparency", "singleSize", "imageSequence", "imageSequenceTransparency")
    private data class NumberOption(val minimum: Double, val maximum: Double, val whole: Boolean = false)
    // The closed schema is shared with assistant/contracts.ts; these are settings,
    // never executable arguments, server choices or new conversion operations.
    private val numbers = mapOf(
        "quality" to NumberOption(1.0, 100.0), "depth" to NumberOption(1.0, 64.0, true),
        "bitrate" to NumberOption(8.0, 2048.0), "sampleRate" to NumberOption(8000.0, 192000.0, true),
        "channels" to NumberOption(1.0, 8.0, true), "fps" to NumberOption(1.0, 120.0),
        "videoBitrate" to NumberOption(16000.0, 100000000.0), "audioBitrate" to NumberOption(8000.0, 2048000.0),
        "imageSequenceFPS" to NumberOption(1.0, 120.0))
    private val choices = mapOf(
        "colorSpace" to setOf("auto", "srgb", "cmyk", "adobe98", "prophoto", "displayp3", "xyz", "lab", "gray"),
        "videoCodec" to setOf("auto", "avc", "hevc", "vp8", "vp9", "av1", "prores"),
        "audioCodec" to setOf("auto", "aac", "opus", "mp3", "vorbis", "flac", "ac3", "eac3", "dts", "pcm-s16", "pcm-s24", "pcm-s32", "pcm-f32", "pcm-f64"))
    private val optionNames = (flags + numbers.keys + choices.keys + "resolution").associateBy { it.lowercase(Locale.ROOT) }

    fun requested(text: String, hasFiles: Boolean): Boolean {
        if (!CoreTestFeatures.conversions) return false
        val instruction = polite.replaceFirst(text.trim(), "")
        if (instruction.length !in 1..2000 || instruction.firstOrNull() in listOf('"', '“', '‘', '\'')) return false
        // Option payloads are data. Their words cannot switch this request to
        // Settings or another action; unsupported assignments clarify below.
        val value = assignment.replace(instruction, " ")
        if (rejected.containsMatchIn(value)) return false
        if (Regex("\\b(?:if|unless|pretend|don't|do not)\\b", RegexOption.IGNORE_CASE).containsMatchIn(value)) return false
        if (!action.containsMatchIn(value)) return false
        if (Regex("\\b(?:settings?|models?|assistant|theme|language|alarm|timer|chat history)\\b", RegexOption.IGNORE_CASE).containsMatchIn(value)) return false
        return hasFiles || targetPattern.containsMatchIn(value) || Regex("\\b(?:files?|documents?|images?|photos?|audio|video|music)\\b", RegexOption.IGNORE_CASE).containsMatchIn(value)
    }

    fun decide(context: Context, text: String, sources: List<LumoAttachment>,
        available: (Context) -> Boolean = DocumentToolPack::usable): Decision {
        if (!requested(text, sources.isNotEmpty())) return Decision.None
        if (sources.any { it.pdf != null } || target(text) in setOf("pdf", "pdfa", "pdf-a")) return Decision.None
        if (!available(context)) return Decision.Clarify(DocumentToolPack.INSTALL_MESSAGE)
        val manifest = try {
            context.assets.open(OfflinePdfAssets.ROOT + "conversion/catalog.json").use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 128 * 1024) return Decision.Clarify("The local conversion catalog could not be verified.")
                    output.write(buffer, 0, count)
                }
                val bytes = output.toByteArray()
                JSONObject(String(bytes, Charsets.UTF_8))
            }
        } catch (_: Exception) { return Decision.Clarify("The local conversion engines are not available in this installation. Your files have not been uploaded or changed.") }
        return decide(manifest, text, sources)
    }

    internal fun decide(manifest: JSONObject, text: String, sources: List<LumoAttachment>): Decision {
        if (!requested(text, sources.isNotEmpty())) return Decision.None
        val target = target(text)
        if (sources.any { it.pdf != null } || target in setOf("pdf", "pdfa", "pdf-a")) return Decision.None
        if (sources.isEmpty()) return Decision.Clarify("Attach the original file and name its output format, for example convert this image to PNG or this audio to MP3. I will return the result in chat.")
        if (target == null) return Decision.Clarify("Name the output format, for example PNG, WebP, DOCX, Markdown, MP3, WAV, MP4, or WebM.")
        if (Regex("\\b(?:then|and then)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) return Decision.Clarify("Convert to one output format at a time. I will return that file before the next operation.")
        if (manifest.optInt("schema") != 1) return Decision.Clarify("The local conversion catalog could not be verified.")
        val engines = manifest.optJSONObject("engines") ?: return Decision.Clarify("The local conversion catalog could not be verified.")
        fun supports(engine: String, extension: String, direction: String): Boolean {
            val entries = engines.optJSONArray(engine) ?: return false
            return (0 until entries.length()).any { entries.optJSONObject(it)?.let { item -> item.optString("extension") == extension && item.optBoolean(direction) } == true }
        }
        if (sources.size > 6 || sources.sumOf { it.bytes.toLong() } > 24L * 1024 * 1024) return Decision.Clarify("Choose up to six files totaling 24 MB or less for chat conversion.")
        val options = options(text) ?: return Decision.Clarify("Use supported conversion options once, with valid values, for example quality=80, videoCodec=av1, or resolution=1920x1080. Unknown or conflicting options have not been applied.")
        for (source in sources) {
            val from = source.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                .takeIf { it.matches(Regex("[a-z0-9][a-z0-9-]{0,19}")) }
                ?: if (source.document == null && source.images.isNotEmpty()) "jpg" else ""
            if (source.document == null && source.images.isEmpty()) return Decision.Clarify("Attach the original file rather than pasted text for conversion.")
            if (source.document?.size == 0) return Decision.Clarify("Choose a nonempty original file for conversion.")
            val image = supports("imagemagick", from, "read") && supports("imagemagick", target, "write")
            val document = supports("pandoc", from, "read") && supports("pandoc", target, "write")
            val sequence = from == "zip" && options.optBoolean("imageSequence") && supports("videoFallback", target, "write")
            val media = (supports("ffmpeg", from, "read") || supports("videoFallback", from, "read")) &&
                (supports("ffmpeg", target, "write") || supports("videoFallback", target, "write"))
            if (!image && !document && !media && !sequence) return Decision.Clarify("${source.name.take(120)} cannot be converted to ${target.uppercase(Locale.ROOT)} by these local engines. Choose a supported input and output pair. Nothing has been uploaded or changed.")
            // Match the adapter's engine priority. A schema-valid setting for a
            // different engine must not be silently ignored by the selected one.
            val applicable = when {
                image -> setOf("quality", "depth", "colorSpace", "transparency", "metadata", "resolution") + if (target == "ico") setOf("singleSize") else emptySet()
                document -> emptySet()
                sequence -> setOf("imageSequence", "imageSequenceFPS", "imageSequenceTransparency", "videoBitrate", "videoCodec")
                else -> setOf("metadata", "sampleRate", "channels", "audioBitrate", "audioCodec") +
                    if (supports("videoFallback", target, "write")) setOf("videoBitrate", "videoCodec") +
                        if (supports("videoFallback", from, "read")) setOf("fps", "resolution") else emptySet()
                    else setOf("bitrate")
            }
            if (options.keys().asSequence().any { it !in applicable }) return Decision.Clarify("One or more requested settings are not supported for this input and output pair. Choose applicable options; no defaults have replaced your request.")
        }
        val params = JSONObject().put("target", target)
        if (options.length() > 0) params.put("options", options)
        return Decision.Run(AssistantPdfPlan(listOf(AssistantPdfPlan.Step("convert-file", params))), "Convert ${sources.size} file${if (sources.size == 1) "" else "s"} to ${target.uppercase(Locale.ROOT)} on this device")
    }

    private fun target(text: String): String? = targetPattern.findAll(assignment.replace(text, " ")).lastOrNull()?.groupValues?.get(1)?.lowercase(Locale.ROOT)?.let { aliases[it] ?: it }

    private fun options(text: String): JSONObject? {
        val result = JSONObject()
        fun put(key: String, value: Any): Boolean {
            if (result.has(key)) {
                val previous = result.get(key)
                return if (previous is Number && value is Number) previous.toDouble() == value.toDouble() else previous == value
            }
            result.put(key, value)
            return true
        }
        fun numeric(raw: String, key: String): Any? {
            val schema = numbers.getValue(key)
            val value = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it in schema.minimum..schema.maximum && (!schema.whole || it % 1.0 == 0.0) } ?: return null
            return if (value % 1.0 == 0.0) value.toInt() else value
        }
        fun dimensions(raw: String): String? {
            if (raw == "auto") return raw
            val match = Regex("^(\\d{1,4})x(\\d{1,4})$").matchEntire(raw) ?: return null
            val width = match.groupValues[1].toInt(); val height = match.groupValues[2].toInt()
            return if (width >= 1 && height >= 1 && width.toLong() * height <= 16_777_216L) "${width}x$height" else null
        }
        val explicit = mutableSetOf<String>()
        for (match in assignment.findAll(text)) {
            val key = optionNames[match.groupValues[1].lowercase(Locale.ROOT)] ?: return null
            if (!explicit.add(key)) return null
            val raw = (match.groups[2]?.value ?: match.groups[3]?.value ?: match.groupValues[4]).lowercase(Locale.ROOT)
            val value: Any = when {
                key in flags -> when (raw) { "true" -> true; "false" -> false; else -> return null }
                key in numbers -> numeric(raw, key) ?: return null
                key in choices -> raw.takeIf { it in choices.getValue(key) } ?: return null
                else -> dimensions(raw) ?: return null
            }
            if (!put(key, value)) return null
        }
        // A malformed assignment must not disappear into the ordinary language.
        // Mask recognized values before reading natural units or output names.
        val natural = assignment.replace(text, " ")
        if ('=' in natural) return null
        fun number(pattern: String, key: String): Boolean {
            for (match in Regex(pattern, RegexOption.IGNORE_CASE).findAll(natural)) {
                val value = numeric(match.groupValues[1], key) ?: return false
                if (!put(key, value)) return false
            }
            return true
        }
        val amount = "([+-]?\\d+(?:\\.\\d+)?)"
        if (!number("\\bquality\\s*(?:of\\s*)?$amount\\b", "quality") ||
            !number("(?<![\\w.])$amount\\s*kbps\\b", "bitrate") ||
            !number("(?<![\\w.])$amount\\s*hz\\b", "sampleRate") ||
            !number("(?<![\\w.])$amount\\s*fps\\b", "fps")) return null
        for (match in Regex("\\b(\\d{1,5})\\s*[x×]\\s*(\\d{1,5})\\b").findAll(natural)) {
            val value = dimensions("${match.groupValues[1]}x${match.groupValues[2]}") ?: return null
            if (!put("resolution", value)) return null
        }
        if (Regex("\\bmono\\b", RegexOption.IGNORE_CASE).containsMatchIn(natural) && !put("channels", 1)) return null
        if (Regex("\\bstereo\\b", RegexOption.IGNORE_CASE).containsMatchIn(natural) && !put("channels", 2)) return null
        if (Regex("\\b(?:keep|preserve|include)\\s+(?:the\\s+)?metadata\\b", RegexOption.IGNORE_CASE).containsMatchIn(natural) && !put("metadata", true)) return null
        if (Regex("\\b(?:image|frame)\\s+sequence\\b", RegexOption.IGNORE_CASE).containsMatchIn(natural) && !put("imageSequence", true)) return null
        return result
    }
}
