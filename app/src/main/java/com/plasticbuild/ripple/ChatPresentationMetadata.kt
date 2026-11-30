package com.plasticbuild.ripple

import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

/** Bounded visible text only; neither hidden prompts nor attachment/OCR contents enter this view. */
internal data class ChatMetadataMessage(val id: String, val role: String, val visible: String?, val documents: Int = 0)
internal data class ChatPresentationMetadata(val fingerprint: String, val title: String, val preview: String)

/** Extractive labels, not a model-generated interpretation or a new factual assertion. */
internal object ChatMetadataGenerator {
    private val spaces = Regex("\\s+")
    private val leadingMarkup = Regex("(?m)^\\s*(?:#{1,6}\\s+|[-*•]\\s+|\\d+[.)]\\s+|>\\s*)")
    private val links = Regex("\\[([^]\\n]+)]\\([^)]*\\)")
    private val sentences = Regex("(?<=[.!?。！？])\\s+|[\\r\\n]+")
    private val prefix = Regex("^(?:please\\s+|(?:could|can|would|will) you(?: please)?\\s+|help me(?: to)?\\s+|(?:i would|i'd) like(?: you to)?\\s+|(?:tell me|teach me)(?: about)?\\s+|(?:explain|describe|summarize|compare|plan|write|create|give me|show me)(?: to me)?\\s+|(?:what is|what are|how do i|how can i)\\s+)", RegexOption.IGNORE_CASE)
    private val formatSuffix = Regex("\\s+(?:in|using|with) (?:one|a|two|three|\\d+)(?: short| brief| simple)? (?:sentence|sentences|paragraph|paragraphs|word|words|bullet points?)\\.?$", RegexOption.IGNORE_CASE)
    private val imageLead = Regex("^(?:(?:the|this) (?:image|photo|picture|screenshot) (?:shows|depicts|contains|displays)|(?:the|this) (?:image|photo|picture) is of)\\s+", RegexOption.IGNORE_CASE)
    private val filler = setOf("hi", "hello", "hey", "thanks", "thank you", "ok", "okay", "yes", "no", "sure", "certainly", "i can help", "how can i help you")
    private fun clean(value: String): String = spaces.replace(
        links.replace(leadingMarkup.replace(value.take(2048), ""), "$1")
            .replace("**", "").replace("__", "").replace("`", ""), " ").trim()
    private fun useful(value: String): Boolean = value.isNotBlank() &&
        value.trim().trimEnd('.', '!', '?', ':').lowercase(Locale.ROOT) !in filler
    private fun clip(value: String, max: Int): String {
        if (value.length <= max) return value
        val prefix = value.take(max - 1).trimEnd { Character.isHighSurrogate(it) }
        val boundary = prefix.lastIndexOf(' ').takeIf { it >= max / 2 }
        return (boundary?.let { prefix.take(it) } ?: prefix).trimEnd() + "…"
    }
    private fun topic(value: String): String {
        var result = clean(sentences.split(value.take(2048), limit = 2).first())
        repeat(5) { result = prefix.replaceFirst(result, "") }
        result = formatSuffix.replace(result, "").replace(Regex("^(?:a|an|the)\\s+", RegexOption.IGNORE_CASE), "")
            .trim().trimEnd('?', '.', ':')
        if (!useful(result)) return ""
        return clip(result, 64).replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    }
    fun fingerprint(messages: List<ChatMetadataMessage>, images: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes)
        }
        add(images.toString())
        messages.take(80).forEach {
            add(it.id); add(it.role); add(it.visible?.take(2048) ?: "<hidden>"); add(it.documents.toString())
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun generate(messages: List<ChatMetadataMessage>, images: Int, fingerprint: String = fingerprint(messages, images)): ChatPresentationMetadata {
        val visible = messages.take(80).mapNotNull { message ->
            message.visible?.let(::clean)?.takeIf(String::isNotBlank)?.let { message.role to it }
        }
        val documents = messages.sumOf { it.documents }
        val title = visible.asSequence().filter { it.first == "user" }.map { topic(it.second) }
            .firstOrNull { it.isNotBlank() }
            ?: visible.asReversed().asSequence().filter { it.first == "assistant" }
                .flatMap { sentences.split(it.second, limit = 4).asSequence() }
                .filter(::useful).map { topic(imageLead.replaceFirst(it, "")) }.firstOrNull { it.isNotBlank() }
            ?: if (images > 0) "Snapshot conversation" else if (documents > 0) "Document conversation" else "New conversation"
        val answer = visible.asReversed().firstOrNull { it.first == "assistant" }?.second
        val preview = if (answer != null) {
            val extract = sentences.split(answer, limit = 3).take(2).joinToString(" ").trim()
            clip(extract, 180)
        } else when {
            images > 0 -> "Photo attachment"
            documents > 0 -> "Document attachment"
            visible.isNotEmpty() -> "Question saved; no response yet."
            messages.isEmpty() -> "Unsent draft"
            else -> "No visible conversation text yet."
        }
        return ChatPresentationMetadata(fingerprint, title, preview)
    }
}

/** Derived presentation only. An absent/stale/corrupt cache never makes the actual chat unreadable. */
internal object ChatMetadataCache {
    const val FILE_NAME = "presentation.json"
    const val MAX_BYTES = 4096L
    private const val VERSION = 2 // Short visible replies are valid summaries, not unanswered questions.
    private val fingerprint = Regex("[a-f0-9]{64}")
    fun read(folder: File, header: ChatSummary): ChatPresentationMetadata? = try {
        val file = File(folder, FILE_NAME)
        if (!ChatManifest.exists(file)) null else {
            val json = AtomicFile(file).openRead().use { JSONObject(ChatManifest.bounded(it, MAX_BYTES).reader(Charsets.UTF_8).readText()) }
            if (json.optInt("version") != VERSION || json.optString("id") != header.id ||
                json.optLong("sourceUpdatedAt") != header.updatedAt || json.optInt("sourceMessageCount") != header.messageCount ||
                json.optInt("sourceImageCount") != header.imageCount) null
            else ChatPresentationMetadata(json.getString("fingerprint"), json.getString("title"), json.getString("preview"))
                .takeIf { fingerprint.matches(it.fingerprint) && it.title.isNotBlank() && it.title.length <= 64 && it.preview.length <= 180 }
        }
    } catch (_: Exception) { null }
    fun encoded(header: ChatSummary, metadata: ChatPresentationMetadata): ByteArray = JSONObject()
        .put("version", VERSION).put("id", header.id).put("sourceUpdatedAt", header.updatedAt)
        .put("sourceMessageCount", header.messageCount).put("sourceImageCount", header.imageCount)
        .put("fingerprint", metadata.fingerprint).put("title", metadata.title).put("preview", metadata.preview)
        .toString().toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_BYTES) }
    fun write(folder: File, encoded: ByteArray) {
        require(encoded.size <= MAX_BYTES)
        // The store holds its lock and verifies the source still exists. Never mkdir here.
        check(folder.isDirectory && ChatManifest.exists(ChatManifest.selected(folder)))
        val atomic = AtomicFile(File(folder, FILE_NAME)); val output = atomic.startWrite()
        try { output.write(encoded); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
    }
    fun apply(header: ChatSummary, metadata: ChatPresentationMetadata?) =
        if (metadata == null) header else header.copy(title = metadata.title, preview = metadata.preview)
}
