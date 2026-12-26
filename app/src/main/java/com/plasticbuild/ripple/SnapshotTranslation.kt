package com.plasticbuild.ripple

import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

/** One saved photo, installed packs only. Never retain recognized text across photos. */
internal object SnapshotTranslation {
    data class Result(val blocks: List<SnapshotAnalysisBlock>, val status: String, val notes: List<String>)

    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    fun run(blocks: List<SnapshotAnalysisBlock>, identify: (String) -> String?,
        installedLanguages: () -> Set<String>, translate: (String, LocalTranslationText) -> String): Result {
        val languages = mutableMapOf<String, String>()
        val answers = mutableMapOf<String, String>()
        val missing = sortedSetOf<String>()
        var uncertain = false
        var failed = false
        var timedOut = false
        // A failed inventory is not evidence of absent packs. Don't query again per block.
        val installed by lazy(LazyThreadSafetyMode.NONE) {
            try { installedLanguages() }
            catch (e: InterruptedException) { throw e }
            catch (e: CancellationException) { throw e }
            catch (e: TimeoutException) { throw e }
            catch (_: Exception) { failed = true; null }
        }
        val translated = blocks.map { block ->
            checkActive()
            val selection = LocalTranslationText(block.text)
            if (!selection.hasWords()) return@map block.copy(translatedText = block.text, sourceLanguage = null)
            if (timedOut) return@map block
            try {
                val sample = selection.detectionText()
                val source = languages.getOrPut(sample) { identify(sample) ?: "und" }
                checkActive()
                when (source) {
                    "en" -> block.copy(translatedText = block.text, sourceLanguage = source)
                    "und" -> { uncertain = true; block.copy(sourceLanguage = source) }
                    else -> {
                        val available = installed ?: return@map block
                        if (source !in available) {
                            missing += source
                            return@map block.copy(sourceLanguage = source)
                        }
                        checkActive()
                        // Detection text omits protected IDs. Key the answer by the full OCR text instead.
                        val answer = answers.getOrPut(block.text) {
                            translate(source, selection).also {
                                require(it.isNotBlank() && it.length <= 32000)
                            }
                        }
                        checkActive()
                        block.copy(translatedText = answer, sourceLanguage = source)
                    }
                }
            } catch (e: InterruptedException) { throw e }
            catch (e: CancellationException) { throw e }
            catch (_: TimeoutException) { timedOut = true; failed = true; block }
            catch (_: Exception) { failed = true; block }
        }
        checkActive()
        val notes = mutableListOf<String>()
        if (missing.isNotEmpty()) notes += "Missing offline translation packs: " + missing.joinToString(", ") +
            ". Install them in Language packs, then Analyze again."
        if (uncertain) notes += "Some short or ambiguous text could not be assigned a language reliably. Its original text was kept."
        if (timedOut) notes += "Offline translation timed out. Original text was kept. Tap Analyze to retry."
        else if (failed) notes += "Some text could not be translated offline. Its original text was kept."
        return Result(translated, when {
            failed -> "failed"
            missing.isNotEmpty() || uncertain -> "unavailable"
            else -> "complete"
        }, notes)
    }
}
