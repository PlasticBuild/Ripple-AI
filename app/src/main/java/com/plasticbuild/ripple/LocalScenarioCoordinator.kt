// SPDX-License-Identifier: GPL-3.0-or-later
package com.plasticbuild.ripple

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.IOException

internal data class LocalScenarioRequest(val question: String, val source: String)

internal object LocalScenarioIntent {
    private val prefix = Regex("^(?:explore (?:a )?scenario|simulate (?:a )?scenario|scenario analysis)\\s*:", RegexOption.IGNORE_CASE)
    fun requested(text: String) = prefix.containsMatchIn(text.trimStart())
    fun parse(text: String): LocalScenarioRequest {
        val value = text.trimStart()
        val match = prefix.find(value) ?: throw IOException("Start with ‘Explore scenario:’ and describe what you want to explore.")
        val body = value.substring(match.range.last + 1)
        val separator = Regex("\\r?\\nSources:\\s*\\r?\\n", RegexOption.IGNORE_CASE).find(body)
        val question = if (separator == null) body.trim() else body.substring(0, separator.range.first).trim()
        val source = if (separator == null) "" else body.substring(separator.range.last + 1)
        if (question.isBlank()) throw IOException("Describe a scenario after ‘Explore scenario:’.")
        if (question.toByteArray(Charsets.UTF_8).size > 768) throw IOException("Keep the scenario question under 768 UTF-8 bytes. Put reference material below a ‘Sources:’ line or attach it.")
        if (source.toByteArray(Charsets.UTF_8).size > 32768) throw IOException("Choose up to 32 KiB of reference text for this scenario.")
        return LocalScenarioRequest(question, source)
    }
}

/** The only portable boundary; completion inherits Ripple's existing runtime. */
internal interface ScenarioPort {
    fun open(question: String, source: String, agents: Int, rounds: Int, contextTokens: Int): Long
    fun query(id: Long, field: Int): Int
    fun read(id: Long, kind: Int): String?
    fun accept(id: Long, sequence: Int, reply: String): Int
    fun close(id: Long): Int
}

internal object LocalScenarioCoordinator {
    suspend fun run(request: LocalScenarioRequest, thorough: Boolean, port: ScenarioPort,
        current: () -> Boolean, status: (Int, Int) -> Unit,
        complete: suspend (String, String, Int) -> String,
        timeoutMs: Long = 90_000): String = withTimeout(timeoutMs) {
        suspend fun guard() {
            currentCoroutineContext().ensureActive()
            if (!current()) throw IOException("The scenario stopped because its chat, model or settings changed. Send a new request to continue.")
        }
        guard()
        val id = port.open(request.question, request.source, if (thorough) 3 else 2, if (thorough) 2 else 1, 4096)
        if (id <= 0) throw IOException(if (id == -3L) "Another scenario is still closing. Try again shortly."
            else "The scenario input exceeds its limits or the native module is unavailable (code $id).")
        var primary: Throwable? = null
        try {
            val calls = port.query(id, 2)
            if (calls !in 3..7) throw IOException("Scenario protocol mismatch.")
            val system = port.read(id, 3) ?: throw IOException("Scenario instructions are unavailable.")
            repeat(calls) {
                guard()
                val step = port.query(id, 1)
                val output = port.query(id, 3)
                if (step != it + 1 || output !in 1..512) throw IOException("Scenario sequence mismatch.")
                val prompt = port.read(id, 1) ?: throw IOException("The scenario prompt could not fit this model's context.")
                status(step, calls)
                val reply = complete(system, prompt, output)
                guard()
                if (port.accept(id, step, reply) != 1) throw IOException("The local model returned an empty or oversized scenario response. Try a shorter question or another model.")
                yield()
            }
            guard()
            if (port.query(id, 4) != 1) throw IOException("The scenario did not finish.")
            port.read(id, 2) ?: throw IOException("The scenario report is unavailable.")
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            // Never invoke global model cancellation here: an unrelated chat may
            // now own inference. Coroutine cancellation is already request scoped.
            try { check(port.close(id) == 1) { "Scenario cleanup failed." } }
            catch (cleanup: Throwable) {
                if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}
