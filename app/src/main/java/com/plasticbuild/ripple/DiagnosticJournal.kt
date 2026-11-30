package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.ArrayDeque

/** Closed, app-authored metadata only. There is intentionally no free-text event API. */
internal enum class DiagnosticEvent {
    SESSION_START, SESSION_STOP, APP_START,
    CTS_CREATED, CTS_CONNECTED, CTS_INTERRUPTED, CTS_DESTROYED,
    INFERENCE_START, INFERENCE_DISPATCH, INFERENCE_END,
    INFERENCE_LOAD_START, INFERENCE_LOAD_END, INFERENCE_GENERATE_START, INFERENCE_FIRST_ANSWER_DELTA,
    // Append only: saved diagnostic rows encode the existing event ordinals.
    BRAVE_READ_START, BRAVE_WAIT_PAGE, BRAVE_WAIT_ATTACHMENT, BRAVE_WAIT_CALLBACK,
    BRAVE_WAIT_ROUND, BRAVE_WAIT_QUESTION, BRAVE_WAIT_COMPLETION, BRAVE_WAIT_ANSWER,
    BRAVE_READ_COMPLETE, BRAVE_READ_REFUSED, BRAVE_READ_FORMAT, BRAVE_READ_TIMEOUT,
    // Native success terminal classification only; append to preserve every saved ordinal.
    INFERENCE_FINISH_COMPLETED, INFERENCE_FINISH_OUTPUT_LIMIT, INFERENCE_FINISH_UNKNOWN,
}
internal enum class DiagnosticOutcome { NONE, SUCCESS, CANCELLED, TIMEOUT, INVALID_REQUEST, IO, MEMORY, UNEXPECTED }
internal enum class DiagnosticModel { NONE, FAST, BALANCED, QUALITY, HIGH_QUALITY, MAX_QUALITY, QWEN35_TEXT, OPTIONAL_TEXT }
internal enum class DiagnosticBackend { NONE, CPU, AUTOMATIC, VULKAN, QUALCOMM_NPU, LLAMA_CPP_HEXAGON }
internal enum class DiagnosticLoadedBackend { NONE, CPU, VULKAN, QUALCOMM_NPU, LLAMA_CPP_HEXAGON }
internal enum class DiagnosticPrivacy { PUBLIC, PRIVATE, UNKNOWN }
internal enum class DiagnosticAbi { ARM64, X86_64, OTHER }
internal data class DiagnosticEnvironment(val versionCode: Int, val sdk: Int, val abi: DiagnosticAbi, val debugBuild: Boolean)
internal data class DiagnosticRow(val sequence: Int, val session: Int, val elapsedMs: Long,
    val event: DiagnosticEvent, val outcome: DiagnosticOutcome, val model: DiagnosticModel,
    val requestedBackend: DiagnosticBackend, val durationMs: Long?, val inferenceSequence: Int? = null,
    val loadedBackend: DiagnosticLoadedBackend = DiagnosticLoadedBackend.NONE, val promptTokens: Int? = null, val outputTokens: Int? = null,
    /** Admitted native output-token limit; dispatch rows only, never text or prompt content. */
    val requestedOutputTokens: Int? = null)

/** Fixed-size journal and strict binary codec, independent of Android UI or Logcat. */
internal class DiagnosticJournal {
    companion object {
        const val MAX_EVENTS = 256
        const val MAX_STORED_BYTES = 16 * 1024
        const val MAX_REPORT_BYTES = 128 * 1024
        const val MAX_DESCRIPTION_CHARS = 1_000
        const val MAX_ELAPSED_MS = 7L * 24 * 60 * 60 * 1_000
        const val MAX_REQUESTED_OUTPUT_TOKENS = 1024 // LocalVisionRuntime.MAX_OUTPUT_TOKENS
        private const val LEGACY_MAGIC = 0x52445031
        private const val V2_MAGIC = 0x52445032
        private const val MAGIC = 0x52445033
    }
    private val rows = ArrayDeque<DiagnosticRow>()
    var enabled = false; private set
    var recording = false; private set
    var blocked = false; private set
    private var nextSequence = 1
    private var session = 0
    val size get() = rows.size
    val lastSequence get() = nextSequence - 1

    fun configure(enabled: Boolean, recording: Boolean) {
        this.enabled = enabled
        this.recording = enabled && recording
        if (!enabled) clear()
    }
    fun nextSession() { session = (session + 1).coerceAtMost(1_000_000) }
    fun start() { if (enabled) recording = true }
    fun stop() { recording = false }
    fun clear() { rows.clear(); nextSequence = 1 }
    fun setPrivateBlocked(value: Boolean) {
        blocked = value
        if (value) clear()
    }
    fun snapshot(): List<DiagnosticRow> = rows.toList()
    fun append(event: DiagnosticEvent, elapsedMs: Long, outcome: DiagnosticOutcome = DiagnosticOutcome.NONE,
        model: DiagnosticModel = DiagnosticModel.NONE, backend: DiagnosticBackend = DiagnosticBackend.NONE,
        durationMs: Long? = null, privacy: DiagnosticPrivacy = DiagnosticPrivacy.UNKNOWN,
        inferenceSequence: Int? = null, loadedBackend: DiagnosticLoadedBackend = DiagnosticLoadedBackend.NONE,
        promptTokens: Int? = null, outputTokens: Int? = null, requestedOutputTokens: Int? = null): Boolean {
        if (!enabled || !recording || blocked || privacy != DiagnosticPrivacy.PUBLIC || nextSequence == Int.MAX_VALUE) return false
        require(elapsedMs in 0..MAX_ELAPSED_MS)
        require(durationMs == null || durationMs in 0..MAX_ELAPSED_MS)
        require(inferenceSequence == null || inferenceSequence in 1..nextSequence)
        require((promptTokens == null) == (outputTokens == null))
        require(promptTokens == null || promptTokens in 0..4096)
        require(outputTokens == null || outputTokens in 0..1024)
        require(validRequested(event, requestedOutputTokens))
        rows.addLast(DiagnosticRow(nextSequence++, session, elapsedMs, event, outcome, model, backend, durationMs,
            inferenceSequence, loadedBackend, promptTokens, outputTokens, requestedOutputTokens))
        while (rows.size > MAX_EVENTS) rows.removeFirst()
        return true
    }
    fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC); out.writeInt(session); out.writeInt(nextSequence); out.writeInt(rows.size)
            rows.forEach { row ->
                out.writeInt(row.sequence); out.writeInt(row.session); out.writeLong(row.elapsedMs)
                out.writeByte(row.event.ordinal); out.writeByte(row.outcome.ordinal)
                out.writeByte(row.model.ordinal); out.writeByte(row.requestedBackend.ordinal)
                out.writeLong(row.durationMs ?: -1)
                out.writeInt(row.inferenceSequence ?: -1); out.writeByte(row.loadedBackend.ordinal)
                out.writeInt(row.promptTokens ?: -1); out.writeInt(row.outputTokens ?: -1)
                out.writeInt(row.requestedOutputTokens ?: -1)
            }
        }
        return buffer.toByteArray().also { check(it.size <= MAX_STORED_BYTES) }
    }
    fun restore(bytes: ByteArray): Boolean {
        if (bytes.size !in 16..MAX_STORED_BYTES) return false
        return try {
            val restored = ArrayDeque<DiagnosticRow>()
            var oldSession = 0; var oldNext = 1
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val magic = input.readInt()
                require(magic == MAGIC || magic == V2_MAGIC || magic == LEGACY_MAGIC)
                val numeric = magic != LEGACY_MAGIC
                oldSession = input.readInt(); oldNext = input.readInt(); val count = input.readInt()
                require(oldSession in 0..1_000_000 && oldNext > 0 && count in 0..MAX_EVENTS)
                var previous = 0
                repeat(count) {
                    val seq = input.readInt(); val owner = input.readInt(); val elapsed = input.readLong()
                    val eventId = input.readUnsignedByte()
                    require(magic != LEGACY_MAGIC || eventId <= DiagnosticEvent.INFERENCE_END.ordinal)
                    val event = DiagnosticEvent.entries.getOrNull(eventId) ?: error("invalid event")
                    val outcome = DiagnosticOutcome.entries.getOrNull(input.readUnsignedByte()) ?: error("invalid outcome")
                    val model = DiagnosticModel.entries.getOrNull(input.readUnsignedByte()) ?: error("invalid model")
                    val backend = DiagnosticBackend.entries.getOrNull(input.readUnsignedByte()) ?: error("invalid backend")
                    val duration = input.readLong()
                    val inference = if (numeric) input.readInt() else -1
                    val loaded = if (numeric) DiagnosticLoadedBackend.entries.getOrNull(input.readUnsignedByte())
                        ?: error("invalid loaded backend") else DiagnosticLoadedBackend.NONE
                    val prompt = if (numeric) input.readInt() else -1
                    val output = if (numeric) input.readInt() else -1
                    // Older journals have no requested limit: absent, never invented.
                    val requested = if (magic == MAGIC) input.readInt() else -1
                    require(inference == -1 || inference in 1..seq)
                    require((prompt == -1) == (output == -1))
                    require(prompt in -1..4096 && output in -1..1024)
                    require(requested == -1 || validRequested(event, requested))
                    require(seq > previous && seq < oldNext && owner in 0..oldSession)
                    require(elapsed in 0..MAX_ELAPSED_MS && duration in -1..MAX_ELAPSED_MS)
                    previous = seq
                    restored.add(DiagnosticRow(seq, owner, elapsed, event, outcome, model, backend, duration.takeIf { it >= 0 },
                        inference.takeIf { it >= 0 }, loaded, prompt.takeIf { it >= 0 }, output.takeIf { it >= 0 },
                        requested.takeIf { it >= 0 }))
                }
                require(input.read() == -1)
            }
            rows.clear(); rows.addAll(restored); session = oldSession; nextSequence = oldNext
            true
        } catch (_: Exception) { false }
    }
    private fun validRequested(event: DiagnosticEvent, requested: Int?) = requested == null ||
        event == DiagnosticEvent.INFERENCE_DISPATCH && requested in 1..MAX_REQUESTED_OUTPUT_TOKENS

    /** Optional user text is separate from automatic events and appears verbatim in the preview. */
    fun report(environment: DiagnosticEnvironment, description: String = ""): String? {
        if (!enabled || blocked) return null
        require(environment.versionCode > 0 && environment.sdk in 1..999)
        require(description.length <= MAX_DESCRIPTION_CHARS && description.none { it.isISOControl() && it != '\n' && it != '\t' })
        return buildString {
            append("Ripple diagnostic report v3\n")
            append("Build code: ${environment.versionCode}\nAndroid API: ${environment.sdk}\n")
            append("ABI: ${environment.abi.name}\nDebug build: ${environment.debugBuild}\n")
            append("Snapshot: ${rows.size} app-only events. Times are relative to each process session.\n")
            append("No chat text, prompts, images, paths, URLs, accounts, user/device identifiers, keys, raw logs or stack traces are collected.\n")
            append("requestedBackend is a preference. loadedBackend is the native load-reported selection, not proof of GPU/NPU operator execution. A missing end event is not a diagnosed crash.\n")
            append("inferenceSequence refers to the INFERENCE_START event number. Load-end duration is the worker load phase including verification and initialization; dispatch, first-answer-delta and end durations are since app request start. Post-load first-answer latency includes prompt processing and decoding. Token counts are native success totals, not stored text. requestedOutputTokens is the admitted native output limit on dispatch rows (-1 when absent or recorded by an older build).\n\n")
            append("INFERENCE_FINISH_* is a closed native-success terminal class linked by inferenceSequence, not whole-answer completion or a CPU/GPU/NPU execution claim.\n")
            rows.forEach { row ->
                append("n=${row.sequence} session=${row.session} elapsedMs=${row.elapsedMs} event=${row.event.name} result=${row.outcome.name} model=${row.model.name} requestedBackend=${row.requestedBackend.name} durationMs=${row.durationMs ?: -1} inferenceSequence=${row.inferenceSequence ?: -1} loadedBackend=${row.loadedBackend.name} promptTokens=${row.promptTokens ?: -1} outputTokens=${row.outputTokens ?: -1} requestedOutputTokens=${row.requestedOutputTokens ?: -1}\n")
            }
            if (description.isNotBlank()) {
                append("\nUser-supplied issue description (explicitly included; not automatic data):\n")
                append(description); append('\n')
            }
        }.also { check(it.toByteArray(Charsets.UTF_8).size <= MAX_REPORT_BYTES) }
    }
}
