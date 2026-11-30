package com.plasticbuild.ripple

import java.io.IOException
import java.io.StringReader
import java.util.Locale
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken

/** App-only categories; neither ordinals nor exception content cross the native/Binder wire. */
internal enum class LocalAnswerRejection {
    PROTECTED_INSTRUCTIONS, INTERNAL_RECORD, RESPONSE_LIMIT, STREAM_MISMATCH;

    val notice: String get() = when (this) {
        PROTECTED_INSTRUCTIONS -> "The assistant repeated its internal instructions instead of a useful answer. Try again, choose a different model, or use the dedicated Copy Text or Translate tool."
        INTERNAL_RECORD -> "The local model returned an internal record instead of an answer. Try again or choose another model."
        RESPONSE_LIMIT -> "The local answer exceeded its display limit."
        STREAM_MISMATCH -> "The local answer stream was incomplete."
    }
}

/** Carries only a fixed category/message, never rejected text or the original exception. */
internal class LocalAnswerRejected(val rejection: LocalAnswerRejection) : IOException(rejection.notice)

/** Tiny local models sometimes quote their hidden instructions as image text. */
internal object AssistantOutputGuard {
    private val words = Regex("[\\p{L}\\p{N}]+(?:['’][\\p{L}\\p{N}]+)*")
    private const val SPAN = 8
    private val detectorBlock = Regex("(?s)<local_object_observations>(.*?)</local_object_observations>")


    /** One reply owns this index; no prompt/index is retained in a global cache. */
    fun compile(systemPrompt: String): CompiledInstructionIndex = CompiledInstructionIndex(systemPrompt)

    fun checked(answer: String, systemPrompt: String, internalDecision: Boolean = false): String =
        checkedWithInstructions(answer, internalDecision) {
            // Buffered callers need only this set, not a streaming continuation map.
            val instructions = instructionTokens(systemPrompt)
            if (instructions.size < SPAN) false else {
                val spans = instructions.windowed(SPAN).mapTo(HashSet()) { it.joinToString(" ") }
                tokens(answer).windowed(SPAN).any { it.joinToString(" ") in spans }
            }
        }

    fun checked(answer: String, instructions: CompiledInstructionIndex, internalDecision: Boolean = false): String =
        checkedWithInstructions(answer, internalDecision) { instructions.repeatsInstructions(answer) }

    private inline fun checkedWithInstructions(answer: String, internalDecision: Boolean,
        repeatsInstructions: () -> Boolean): String {
        if (answer.contains(AssistantHelpProtocol.MARKER, ignoreCase = true)) {
            if (internalDecision && AssistantHelpProtocol.parse(answer) is AssistantHelpDecision.Delegate) return answer
            throw LocalAnswerRejected(LocalAnswerRejection.INTERNAL_RECORD)
        }
        if (answer.contains("local_attachment_summary", ignoreCase = true)) throw LocalAnswerRejected(LocalAnswerRejection.INTERNAL_RECORD)
        // This app-owned reminder is attached near the newest native input, not
        // persisted in the conversation or necessarily part of systemPrompt.
        if (answer.contains(LocalAssistantCapabilities.REMINDER_MARKER, ignoreCase = true)) throw LocalAnswerRejected(LocalAnswerRejection.INTERNAL_RECORD)
        // Saved user facts are reference data, not secret instructions. A correct
        // answer may quote those facts verbatim when the user asks about them.
        if (repeatsInstructions()) throw LocalAnswerRejected(LocalAnswerRejection.PROTECTED_INSTRUCTIONS)
        return answer
    }

    /** Both complete-answer checks and suffix withholding use the same immutable preparation. */
    class CompiledInstructionIndex internal constructor(systemPrompt: String) {
        private val spans: Set<String>
        private val continuations: Map<List<String>, Set<String>>

        init {
            val protected = HashSet<String>()
            val suffixes = HashMap<List<String>, MutableSet<String>>()
            instructionTokens(systemPrompt).windowed(SPAN).forEach { span ->
                protected.add(span.joinToString(" "))
                for (count in 1..SPAN) {
                    suffixes.getOrPut(span.take(count - 1)) { HashSet() }.add(span[count - 1])
                }
            }
            spans = protected.toSet()
            continuations = suffixes.mapValues { it.value.toSet() }
        }

        internal fun repeatsInstructions(answer: String): Boolean = spans.isNotEmpty() &&
            tokens(answer).windowed(SPAN).any { it.joinToString(" ") in spans }

        internal fun mayCompleteSpan(prefix: List<String>, last: String, mutableLast: Boolean): Boolean {
            val targets = continuations[prefix] ?: return false
            return if (mutableLast) targets.any { it.startsWith(last) } else last in targets
        }
    }

    /**
     * Retain only a suffix that can still become a protected eight-word span.
     * A word at the delta boundary (including a pending apostrophe) is not final.
     * Complete-output validation remains the authority before every publication.
     */
    class StreamingEchoGuard(private val instructions: CompiledInstructionIndex) {
        constructor(systemPrompt: String) : this(compile(systemPrompt))

        fun safeEnd(value: String): Int {
            // A split UTF-16 surrogate must not turn a published delimiter into a letter.
            val limit = if (value.isNotEmpty() && Character.isHighSurrogate(value.last())) value.length - 1 else value.length
            val matches = words.findAll(value.substring(0, limit)).toList()
            if (matches.isEmpty()) return limit
            val last = matches.last()
            val tail = value.substring(last.range.last + 1, limit)
            val mutableLast = tail.isEmpty() || tail == "'" || tail == "’"
            var end = if (mutableLast) last.range.first else limit
            if (mutableLast && last.value.any { it.code > 127 }) {
                // Locale.ROOT lowercasing can depend on a following Unicode letter
                // (for example Greek final sigma). Keep the original eight-word
                // tail until this token is delimited rather than guess its future form.
                return minOf(end, matches[(matches.size - SPAN).coerceAtLeast(0)].range.first)
            }
            val normalized = matches.map { normalize(it.value) }
            for (start in (matches.size - SPAN).coerceAtLeast(0) until matches.size) {
                if (instructions.mayCompleteSpan(normalized.subList(start, normalized.lastIndex), normalized.last(), mutableLast))
                    end = minOf(end, matches[start].range.first)
            }
            return end
        }
    }

    private fun instructionTokens(systemPrompt: String): List<String> {
        val instructionOnly = systemPrompt.replace(Regex("(?s)<user_memory>.*?</user_memory>"), " ")
            .replace(detectorBlock) { match -> if (detectorData(match.groupValues[1])) " " else match.value }
        return tokens(instructionOnly)
    }

    /** Only bounded generated summaries or structured category/box data are reference. Guidance stays protected. */
    private fun detectorData(value: String): Boolean {
        if (ObjectObservationText.isReferenceData(value)) return true
        if (value.length > 12_000) return false
        return runCatching {
            JsonReader(StringReader(value)).use { reader ->
                reader.isLenient = false
                reader.beginArray()
                var count = 0
                while (reader.hasNext()) {
                    require(++count <= 25)
                    val fields = HashSet<String>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val field = reader.nextName()
                        require(fields.add(field)) // Duplicate or disguised keys cannot hide arbitrary prose.
                        when (field) {
                            "label" -> { require(reader.peek() == JsonToken.STRING); require(reader.nextString() in ObjectObservationText.labels) }
                            "confidence" -> {
                                require(reader.peek() == JsonToken.NUMBER)
                                val score = reader.nextDouble()
                                require(score.isFinite() && score in 50.0..100.0 && score == score.toInt().toDouble())
                            }
                            "box" -> {
                                reader.beginArray()
                                val coordinates = List(4) { require(reader.peek() == JsonToken.NUMBER); reader.nextDouble() }
                                reader.endArray()
                                require(coordinates.all { it.isFinite() && it in 0.0..1.0 } &&
                                    coordinates[0] < coordinates[2] && coordinates[1] < coordinates[3])
                            }
                            else -> error("Not detector data")
                        }
                    }
                    reader.endObject()
                    require(fields == setOf("label", "confidence", "box"))
                }
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            true
        }.getOrDefault(false)
    }

    /** Never expose a prefix before the final output has passed the echo check. */
    suspend fun buffered(systemPrompt: String, update: (String) -> Unit, internalDecision: Boolean = false, generate: suspend () -> String): String {
        val answer = checked(generate(), systemPrompt, internalDecision)
        if (!internalDecision) update(answer)
        return answer
    }

    private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace('’', '\'')
    private fun tokens(value: String) = words.findAll(value).map { normalize(it.value) }.toList()
}
