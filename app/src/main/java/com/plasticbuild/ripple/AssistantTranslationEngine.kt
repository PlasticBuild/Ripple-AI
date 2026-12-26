package com.plasticbuild.ripple

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.*
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Installed models only. This path never calls downloadModelIfNeeded or a chat provider. */
internal object AssistantTranslationEngine {
    const val TIMEOUT_MS = 15_000L
    sealed interface Result {
        data class Success(val text: String, val source: String, val target: String) : Result {
            val verbatim: Boolean get() = source == ScreenTranslationPlan.VERBATIM
        }
        data class Unavailable(val message: String, val missingPacks: Boolean = false) : Result
    }
    interface Backend {
        suspend fun identify(text: String): String?
        suspend fun installedLanguages(): Set<String>
        fun open(source: String, target: String): Session
    }
    interface Session : AutoCloseable {
        suspend fun translate(text: String): String
    }

    suspend fun run(request: AssistantTranslationRequest, backend: Backend, ownerAvailable: () -> Boolean,
        progress: suspend (String) -> Unit = {}, timeoutMs: Long = TIMEOUT_MS): Result {
        fun current() {
            if (!ownerAvailable()) throw CancellationException("Translation owner retired")
        }
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                currentCoroutineContext().ensureActive(); current()
                progress("Checking on-device translation…")
                currentCoroutineContext().ensureActive(); current()
                val plan = LocalTranslationText(request.text)
                if (!plan.hasWords()) return@withTimeoutOrNull Result.Success(
                    request.text, ScreenTranslationPlan.VERBATIM, request.target)
                val source = request.source ?: backend.identify(plan.detectionText())
                currentCoroutineContext().ensureActive(); current()
                if (source == null || source == "und") return@withTimeoutOrNull Result.Unavailable(
                    "The source language is unclear. Specify it, for example ‘translate hello from English to ${AssistantTranslationRequest.languageName(request.target)}’.")
                if (source == request.target) return@withTimeoutOrNull Result.Success(request.text, source, request.target)
                val installed = backend.installedLanguages()
                currentCoroutineContext().ensureActive(); current()
                val missing = linkedSetOf(source, request.target).filter { it != "en" && it !in installed }
                if (missing.isNotEmpty()) return@withTimeoutOrNull Result.Unavailable(
                    "Install ${missing.joinToString(" and ", transform = AssistantTranslationRequest::languageName)} in Settings → Offline language packs, then retry. Nothing was downloaded or sent online.", true)
                progress("Translating on this device…")
                currentCoroutineContext().ensureActive(); current()
                val session = backend.open(source, request.target)
                try {
                    // A single owner, session and deadline cover all fields. Keep literal IDs and
                    // links out of the model and include them in the final output budget.
                    val parts = plan.parts()
                    var remaining = 4096 - (request.text.length - parts.sumOf { it.length })
                    val answers = HashMap<String, String>()
                    for (part in parts) {
                        currentCoroutineContext().ensureActive(); current()
                        val answer = answers.getOrPut(part) { session.translate(part) }
                        currentCoroutineContext().ensureActive(); current()
                        if (answer.isBlank() || answer.length > remaining) return@withTimeoutOrNull Result.Unavailable(
                            "The on-device translator could not return a short result. Try a shorter phrase.")
                        remaining -= answer.length
                    }
                    Result.Success(plan.translated { answers.getValue(it) }, source, request.target)
                } finally { session.close() }
            }
            currentCoroutineContext().ensureActive(); current()
            result ?: Result.Unavailable("On-device translation timed out. Try again with a shorter phrase; nothing was sent online.")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive(); current()
            Result.Unavailable("On-device translation is unavailable. Check Offline language packs in Settings, then retry.", true)
        }
    }

    fun backend(context: Context): Backend = MlBackend(context.applicationContext ?: context)
    private class MlBackend(private val app: Context) : Backend {
        private suspend fun initialize() = withContext(Dispatchers.Default) { TranslationEngine.initialize(app) }
        override suspend fun identify(text: String): String? {
            initialize()
            val identifier = LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(.01f).build())
            val lifetime = TranslationEngine.TaskLease(null, identifier::close)
            return try { TranslationLanguages.resolve(lifetime.track(identifier.identifyPossibleLanguages(text)).awaitResult(), text).takeUnless { it == "und" } }
            finally { lifetime.close() }
        }
        override suspend fun installedLanguages(): Set<String> {
            initialize()
            return RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java).awaitResult().map { it.language }.toSet()
        }
        override fun open(source: String, target: String): Session {
            val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build())
            val lifetime = TranslationEngine.TaskLease(null, translator::close)
            return object : Session {
                override suspend fun translate(text: String): String = lifetime.track(translator.translate(text)).awaitResult()
                override fun close() { lifetime.close() }
            }
        }
    }
    /** SDK tasks may complete late; a canceled continuation never publishes their result. */
    private suspend fun <T : Any> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        val pending = AtomicReference<CancellableContinuation<T>?>(continuation)
        continuation.invokeOnCancellation { pending.set(null) }
        addOnCompleteListener(Executor { it.run() }) { task ->
            val consumer = pending.getAndSet(null) ?: return@addOnCompleteListener
            if (!consumer.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                val value = task.result
                if (value != null) consumer.resume(value)
                else consumer.resumeWithException(IllegalStateException("Empty translation task"))
            } else consumer.resumeWithException(task.exception ?: IllegalStateException("Translation task ended"))
        }
    }
}
