package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID

/** A chat turn owns exactly one transient conversion, including its inline renderer and byte copies. */
internal object AssistantPdfJobs {
    internal class LocalConversionUnavailable(message: String) : IOException(message)
    internal class Canceled(message: String) : IOException(message)
    const val EXTRA_ID = "assistant_pdf_job"
    private var active: Ticket? = null

    internal class Ticket internal constructor(
        val id: String,
        sourcePlan: JSONObject,
        val inputs: List<AssistantPdfJobServer.Input>,
        private val report: (String) -> Unit,
    ) {
        private val nonce = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val redirectScheme = "ripplejob" + nonce.take(32)
        val returnUrl = "$redirectScheme://result?nonce=$nonce"
        val plan = JSONObject(sourcePlan.toString()).put("id", id).put("returnUrl", returnUrl)
        internal val result = CompletableDeferred<List<LumoAttachment>>()
        internal var closeOwner: (() -> Unit)? = null
        private var pending: List<LumoAttachment>? = null
        private var failure: IOException? = null
        @Volatile private var retired = false
        private var allowNoOutput = false

        @Synchronized internal fun permitNoExportClose() {
            check(!retired && pending == null && failure == null && !result.isCompleted)
            allowNoOutput = true
        }

        fun progress(value: String) { if (!retired && !result.isCompleted) report(value.take(160)) }
        @Synchronized fun pendingOutputs(outputs: List<AssistantPdfJobServer.Output>) {
            try {
                check(!retired && pending == null && failure == null && !result.isCompleted)
                require(outputs.size in (if (allowNoOutput) 0 else 1)..6 && outputs.sumOf { it.bytes.size.toLong() } <= 24L * 1024 * 1024)
                pending = outputs.map { file ->
                    val name = OfflinePdfBridge.filename(file.name)
                    if (file.mime.substringBefore(';').equals("application/pdf", true)) LumoAttachment(name, pdf = LumoPdf.fromBytes(file.bytes))
                    else {
                        val mime = LumoDocument.canonicalMime(file.mime) ?: throw IOException("Unsupported result type")
                        val document = LumoDocument.fromBytes(file.bytes, mime)
                        val text = if (mime.startsWith("text/") || mime in setOf("application/json", "application/xml"))
                            runCatching { LumoAttachments.decodeText(file.bytes) }.getOrNull() else null
                        LumoAttachment(name, text = text, document = document)
                    }
                }
            } catch (_: Exception) {
                pending = null
                if (failure !is Canceled) failure = IOException("The conversion result could not be verified. Your original files are unchanged.")
            } finally { outputs.forEach { it.bytes.fill(0) } }
        }
        @Synchronized fun fail(reason: AssistantPdfJobServer.FailureReason) {
            if (!retired && !result.isCompleted && failure !is Canceled) {
                pending = null
                val steps = plan.optJSONArray("steps")
                val message = "This document operation could not finish. Your original files are unchanged. Try a smaller file or different options."
                failure = when {
                    reason == AssistantPdfJobServer.FailureReason.USER_CANCELLED -> Canceled("Document processing was canceled. Your original files are unchanged.")
                    steps?.length() == 1 && steps.optJSONObject(0)?.optString("tool") == "convert-file" -> LocalConversionUnavailable(message)
                    else -> IOException(message)
                }
            }
        }
        /** The owned renderer return is required; an HTTP upload alone is never success. */
        @Synchronized fun browserReturned(uri: Uri?): Boolean {
            if (retired || result.isCompleted) return false
            if (uri?.toString() != returnUrl) {
                result.completeExceptionally(Canceled("Document processing was canceled. Your original files are unchanged.")); return false
            }
            val files = pending
            if (failure != null || files == null) {
                result.completeExceptionally(failure ?: IOException("The document operation returned no verified file.")); return false
            }
            result.complete(files); return true
        }
        @Synchronized fun cancel(message: String = "Document processing was canceled. Your original files are unchanged.") {
            if (!result.isCompleted) result.completeExceptionally(Canceled(message))
        }
        @Synchronized fun unavailable(message: String) {
            if (retired || result.isCompleted) return
            val steps = plan.optJSONArray("steps")
            result.completeExceptionally(if (failure is Canceled) failure!!
                else if (steps?.length() == 1 && steps.optJSONObject(0)?.optString("tool") == "convert-file")
                    LocalConversionUnavailable(message.take(240)) else IOException(message.take(240)))
        }
        @Synchronized internal fun retire() {
            retired = true; pending = null; inputs.forEach { it.bytes.fill(0) }
        }
    }

    /** This registry is in the main process; the automatic owner never runs in the manual :pdf process. */
    @Synchronized fun claim(id: String?, closeOwner: () -> Unit): Ticket? {
        val ticket = active?.takeIf { it.id == id && it.closeOwner == null && !it.result.isCompleted } ?: return null
        ticket.closeOwner = closeOwner; return ticket
    }
    @Synchronized fun hasActiveJob(): Boolean = active != null
    @Synchronized fun cancelActive(id: String? = null, message: String = "Document processing was stopped. Your original files are unchanged.") {
        active?.takeIf { id == null || it.id == id }?.cancel(message)
    }

    suspend fun execute(context: Context, host: Activity?, plan: AssistantPdfPlan, sources: List<LumoAttachment>,
                        progress: (String) -> Unit,
                        visual: AssistantPdfVisualTools.Selection? = null,
                        onVisualSession: (requestOwner: String, session: org.mozilla.geckoview.GeckoSession?) -> Unit = { _, _ -> },
                        ): List<LumoAttachment> = withContext(Dispatchers.Main.immediate) {
        if (!DocumentToolPack.installed(context)) {
            progress("Setting up the included document tools…")
            if (!DocumentToolPack.prepare(context) { done, total ->
                progress(if (total > 0) "Setting up the included document tools… ${done * 100 / total}%" else "Setting up the included document tools…")
            }) throw IOException(DocumentToolPack.INSTALL_MESSAGE)
        }
        if (host == null || host.isFinishing || host.isDestroyed ||
            host is LifecycleOwner && !host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            throw IOException("Return to Ripple chat and send this document request again.")
        val keyguard = host.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || keyguard.isDeviceLocked || keyguard.isKeyguardLocked) throw IOException("Unlock your phone to process this document.")
        require(plan.steps.size in 1..8 && sources.size in (if (visual?.allowsEmptyInputs == true) 0 else 1)..6)
        if (visual != null) require(plan.steps.size == 1 && plan.steps.single().tool == visual.route &&
            plan.steps.single().params.length() == 0) { "A visual tool must be opened as a separate explicit operation." }
        val inputs = withContext(Dispatchers.Default) {
            val prepared = mutableListOf<AssistantPdfJobServer.Input>()
            try { sources.forEach { prepared += input(it) }; prepared.toList() }
            catch (failure: Throwable) { prepared.forEach { it.bytes.fill(0) }; throw failure }
        }
        if (inputs.sumOf { it.bytes.size.toLong() } > 24L * 1024 * 1024) { inputs.forEach { it.bytes.fill(0) }; throw IOException("These document inputs exceed the 24 MB chat limit.") }
        val ticket = Ticket(UUID.randomUUID().toString(), plan.json(), inputs, progress).also {
            if (visual != null) it.permitNoExportClose()
        }
        synchronized(this@AssistantPdfJobs) {
            if (active != null) { ticket.retire(); throw IOException("Another document operation is still running. Finish or cancel it first.") }
            active = ticket
        }
        try {
            progress("Working on your document on this device…")
            coroutineScope {
                val renderer = GeckoInlineDocumentHost(context.applicationContext, ticket, visual, onVisualSession) {
                    synchronized(this@AssistantPdfJobs) { active === ticket } && !ticket.result.isCompleted &&
                        !host.isFinishing && !host.isDestroyed &&
                        (host !is LifecycleOwner || host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) &&
                        !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
                }
                val child = launch(start = CoroutineStart.LAZY) {
                    try {
                        renderer.execute()
                        if (!ticket.result.isCompleted) ticket.cancel()
                    } catch (cancelled: CancellationException) {
                        ticket.cancel()
                        throw cancelled
                    } catch (_: Exception) {
                        // Containment/setup/cleanup errors never become online-fallback eligibility.
                        ticket.cancel("Document processing stopped because its private engine could not finish safely. Your original files are unchanged.")
                    }
                }
                ticket.closeOwner = { renderer.cancel(); child.cancel() }
                val lifecycle = (host as? LifecycleOwner)?.lifecycle
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) {
                        renderer.cancel()
                        child.cancel()
                        ticket.cancel()
                    }
                }
                lifecycle?.addObserver(observer)
                try {
                    child.start()
                    awaitOwnedResult(if (visual == null) 150_000 else VISUAL_SESSION_TIMEOUT_MS) { ticket.result.await() }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        lifecycle?.removeObserver(observer)
                        renderer.cancel()
                        child.cancelAndJoin()
                    }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                // Only retire the registry and zero inputs after the scoped renderer has closed.
                // A timed-out Gecko clear retains its independent runtime lease until actual ACK.
                synchronized(this@AssistantPdfJobs) { if (active === ticket) active = null }
                ticket.closeOwner?.invoke(); ticket.closeOwner = null; ticket.retire()
            }
        }
    }

    /** Translate only our own deadline to a visible, non-fallback failure. Parent/inner cancellation
     * keeps its original meaning; the caller still joins owned cleanup in its existing finally. */
    internal suspend fun <T : Any> awaitOwnedResult(timeoutMs: Long, await: suspend () -> T): T {
        require(timeoutMs > 0)
        val result = withTimeoutOrNull(timeoutMs) { await() }
        currentCoroutineContext().ensureActive()
        return result ?: throw Canceled("Document processing timed out. Your original files are unchanged. Try a smaller file or different options.")
    }

    // Editing has a finite owner lifetime; initialization and cleanup retain their own deadlines.
    internal const val VISUAL_SESSION_TIMEOUT_MS = 30L * 60 * 1000

    private fun input(file: LumoAttachment): AssistantPdfJobServer.Input {
        val pdf = file.pdf
        val document = file.document
        val name = OfflinePdfBridge.filename(file.name)
        return when {
            pdf != null -> AssistantPdfJobServer.Input(name, "application/pdf", pdf.bytes)
            document != null -> AssistantPdfJobServer.Input(name, document.mime, document.bytes)
            file.images.size == 1 -> AssistantPdfJobServer.Input(name.substringBeforeLast('.') + ".jpg", "image/jpeg", Base64.decode(file.images.single().jpeg, Base64.DEFAULT))
            file.text != null -> AssistantPdfJobServer.Input(name, "text/plain", file.text.toByteArray(Charsets.UTF_8))
            else -> throw IOException("Attach a supported original document or image for this operation.")
        }.also { require(it.bytes.size in 1..LumoAttachments.MAX_FILE_BYTES) { "Choose a nonempty document smaller than 12 MB." } }
    }
}
