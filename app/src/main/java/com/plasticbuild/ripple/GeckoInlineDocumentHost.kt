// Public signatures reviewed against the official GeckoView157.0.20261005135250 source JAR.
package com.plasticbuild.ripple

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.io.IOException
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.coroutines.coroutineContext

/** Dedicated document runtime only. Never give this instance to chat browsing. Main-thread API. */
internal object GeckoDocumentRuntime {
    val ownership = InlineDocumentRuntimeOwner()
    private var runtime: GeckoRuntime? = null
    private var requestGate: GeckoDocumentRequestGate? = null
    fun get(context: Context): GeckoRuntime = runtime ?: GeckoRuntime.create(
        context.applicationContext,
        GeckoRuntimeSettings.Builder().remoteDebuggingEnabled(false).debugLogging(false)
            .consoleOutput(false).aboutConfigEnabled(false).crashHandler(null).webManifest(false)
            .configFilePath(startupConfig(context).absolutePath).build(),
    ).also { created ->
        // No external Activity or service-worker window is ever accepted.
        created.setActivityDelegate { null }
        created.setServiceWorkerDelegate { GeckoResult.fromValue(null) }
        runtime = created
    }
    fun gate(engine: GeckoRuntime): GeckoDocumentRequestGate = requestGate
        ?: GeckoDocumentRequestGate(engine).also { requestGate = it }

    private fun startupConfig(context: Context): File {
        val data = context.assets.open("document-gate/runtime.yaml").use { it.readBytes() }
        require(data.size <= 4096 && sha(data) == "06b411e90425d175434097f3fae05e92d03d4a1c2029104d0bc617ee0de521f2")
        val file = File(context.noBackupFilesDir, "ripple-document-runtime.yaml")
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try { stream.write(data); atomic.finishWrite(stream) }
        catch (failure: Throwable) { atomic.failWrite(stream); throw failure }
        require(file.readBytes().contentEquals(data))
        return file
    }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Runtime-owned gate channel. Its native-only asset credential is never persisted or logged.
 * It never retains a Ticket, Activity, or document bytes. */
internal class GeckoDocumentRequestGate(private val engine: GeckoRuntime) : WebExtension.MessageDelegate {
    private class Permit(val origin: String, val generation: String, val assetAccess: String, val owner: InlineDocumentCoordinator) {
        val ready = CompletableDeferred<Unit>()
        var setupReady = false
        var armed = false
    }
    private var permit: Permit? = null
    private val channel = InlineDocumentGateChannel<WebExtension.Port> { it.disconnect() }
    private val port: WebExtension.Port? get() = channel.current

    suspend fun arm(origin: String, generation: String, assetAccess: String, owner: InlineDocumentCoordinator): Boolean {
        require(Regex("doc-[a-f0-9]{64}").matches(assetAccess))
        check(permit == null)
        val active = Permit(origin, generation, assetAccess, owner).also { permit = it }
        return withTimeoutOrNull(10_000) {
            // Keep accepted channels until their actual extension-disconnect callback. Gecko157
            // can deliver a queued callback after public disconnect(), shutting its dispatcher twice.
            // Re-query local installation/private permission after each acknowledged ALL clear.
            // A permission change may restart the extension; every job still needs a fresh arm ACK.
            val installed = engine.webExtensionController.ensureBuiltIn(
                "resource://android/assets/document-gate/", EXTENSION_ID,
            ).awaitResult()
            if (permit !== active || !owner.mayLoad()) return@withTimeoutOrNull false
            // The pinned implementation reloads an active extension on every setter call,
            // even when unchanged. Re-query metadata each job; change permission only if needed.
            val allowed = if (installed.metaData.allowedInPrivateBrowsing) installed
                else engine.webExtensionController.setAllowedInPrivateBrowsing(installed, true).awaitResult()
            if (permit !== active || !owner.mayLoad() || !allowed.metaData.allowedInPrivateBrowsing)
                return@withTimeoutOrNull false
            allowed.setMessageDelegate(this@GeckoDocumentRequestGate, NATIVE_APP)
            active.setupReady = true
            port?.let(::sendArm)
            active.ready.await()
            permit === active && active.armed && port != null && owner.mayLoad()
        } == true
    }

    fun revoke(generation: String) {
        val active = permit?.takeIf { it.generation == generation } ?: return
        permit = null // Release the coordinator reference before any asynchronous callback.
        active.armed = false
        val current = port ?: return
        try { current.postMessage(JSONObject().put("version", 2).put("kind", "disarm").put("generation", generation)) }
        catch (failure: Exception) {
            // Do not manually dispose an accepted port: its queued extension-disconnect event
            // owns retirement. This exception still quarantines the runtime during teardown.
            throw failure
        }
        // Keep the metadata-only channel idle. JS has no origin after disarm; no reconnect loop
        // or per-job native delegate survives. Session/server close also revoke the old endpoint.
    }

    override fun onConnect(candidate: WebExtension.Port) {
        try {
            if (candidate.name != NATIVE_APP || candidate.sender.webExtension.id != EXTENSION_ID ||
                candidate.sender.session != null ||
                candidate.sender.environmentType != WebExtension.MessageSender.ENV_TYPE_EXTENSION) {
                candidate.disconnect(); return
            }
            // Duplicate ports are rejected before installing listeners. Never replace/disconnect
            // an accepted channel while a queued extension-disconnect may still refer to it.
            if (!channel.accept(candidate)) return
            candidate.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, sender: WebExtension.Port) {
                    if (sender !== port) return
                    try {
                        val active = permit ?: return
                        if (!active.owner.mayLoad()) return
                        val record = message as? JSONObject ?: return
                        if (record.opt("version") == 2 && record.optString("kind") == "gate-connected") sendArm(sender)
                        if (active.setupReady && record.opt("version") == 2 && record.optString("kind") == "armed" &&
                            record.optString("generation") == active.generation && record.optString("origin") == active.origin &&
                            record.opt("assetAccess") == active.assetAccess) {
                            active.armed = true
                            active.ready.complete(Unit)
                        }
                    } catch (_: Exception) { containmentFailed() }
                }
                override fun onDisconnect(sender: WebExtension.Port) {
                    if (!channel.disconnected(sender)) return
                    val active = permit
                    if (active?.armed == true) {
                        active.armed = false
                        active.owner.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
                    }
                    // Unarmed startup ports may retire during the private-mode restart, within
                    // the same original10s handshake deadline. A successor must ACK again.
                }
            })
            sendArm(candidate)
        } catch (_: Exception) { containmentFailed() }
    }

    private fun sendArm(candidate: WebExtension.Port) {
        val active = permit ?: return
        if (candidate !== port || !active.setupReady || !active.owner.mayLoad()) return
        candidate.postMessage(JSONObject().put("version", 2).put("kind", "arm").put("origin", active.origin)
            .put("generation", active.generation).put("assetAccess", active.assetAccess))
    }

    private fun containmentFailed() {
        permit?.let { it.armed = false; it.owner.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL) }
        // Accepted-channel retirement belongs only to its actual disconnect callback. The
        // coordinator revokes the permit and closes the owned session/server on this failure.
    }

    private suspend fun <T : Any> GeckoResult<T>.awaitResult(): T {
        val completion = CompletableDeferred<T>()
        accept({ value ->
            if (value == null) completion.completeExceptionally(IOException("Document request gate setup did not finish"))
            else completion.complete(value)
        }, { completion.completeExceptionally(IOException("Document request gate setup did not finish")) })
        return completion.await()
    }
    companion object {
        private const val EXTENSION_ID = "ripple-document-gate@local.invalid"
        private const val NATIVE_APP = "ripple_document_gate"
    }
}

internal class GeckoInlineDocumentHost(
    private val context: Context,
    private val ticket: AssistantPdfJobs.Ticket,
    private val visual: AssistantPdfVisualTools.Selection? = null,
    private val onVisualSession: (String, GeckoSession?) -> Unit = { _, _ -> },
    private val ownerAvailable: () -> Boolean,
) {
    private val startupTrace = if (BuildConfig.DEBUG) RippleDocStartup { event ->
        Log.i("RippleDocStartup", event.name)
    } else null
    private val generation = ByteArray(32).also(SecureRandom()::nextBytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private var runtime: GeckoRuntime? = null
    private var session: GeckoSession? = null
    private var server: AssistantPdfJobServer? = null
    private var assetLease: java.io.Closeable? = null
    private var gate: GeckoDocumentRequestGate? = null
    private var offscreenDisplay: InlineDocumentOffscreenDisplay? = null
    private var drawingCleanup: Deferred<Unit> = CompletableDeferred(Unit)
    private var revoked = false
    private var ownedReturnObserved = false
    private var entryEnabled = false
    private val selectedOcr = PdfOcrSettings.selected(context)
    private val visualPage = visual?.let { InlinePdfVisualPage(it, InlinePdfVisualTheme.snapshot(context)) }
    private lateinit var coordinator: InlineDocumentCoordinator

    /** Gecko surface synchronization can block Main; consumer/thread and storage callbacks are awaited independently. */
    private val resources = object : InlineDocumentCoordinator.Resources {
        override fun revokeNetwork() {
            startupTrace?.retire()
            revoked = true
            entryEnabled = false
            server?.revokeAssetAccess()
            gate?.revoke(generation)
        }
        override fun closeRenderer() {
            val owned = session
            session = null
            val drawing = offscreenDisplay
            offscreenDisplay = null
            try { if (visual != null) onVisualSession(ticket.id, null) }
            finally {
                val closeOwned: () -> Unit = {
                    if (owned != null) { try { owned.setActive(false) } finally { owned.close() } }
                }
                if (drawing != null) drawingCleanup = drawing.close(closeOwned)
                else closeOwned()
            }
        }
        override fun closeTransport() {
            try { server?.close() } finally { server = null; assetLease?.close(); assetLease = null }
        }
        override fun clearStorage(): Deferred<Unit> {
            val actual = CompletableDeferred<Unit>() // No canceled caller Job is its parent.
            val engine = runtime ?: throw IOException("Document runtime cleanup could not start")
            engine.storageController.clearData(StorageController.ClearFlags.ALL).accept(
                { actual.complete(Unit) },
                { actual.completeExceptionally(IOException("Document runtime cleanup did not finish")) },
            )
            return InlineDocumentOffscreenDisplay.awaitCleanup(actual, drawingCleanup)
        }
    }

    suspend fun execute() = withContext(Dispatchers.Main.immediate) {
        val lease = GeckoDocumentRuntime.ownership.acquire()
            ?: throw AssistantPdfJobs.Canceled("The previous document engine is still closing. Try again after it finishes.")
        coordinator = InlineDocumentCoordinator(ticket.returnUrl, lease, resources, ownerAvailable,
            executionTimeoutMs = if (visual == null) 150_000 else AssistantPdfJobs.VISUAL_SESSION_TIMEOUT_MS)
        val outcome = coordinator.run {
            try {
            assetLease = DocumentToolPack.lease(context)
            runtime = GeckoDocumentRuntime.get(context)
            // Create/register the transport synchronously before any cancellable setup suspension.
            // Server owns the input copies, and closes native OCR on every terminal/owner path.
            val activeTrace = startupTrace // Server callback retains only fixed-event trace state.
            server = AssistantPdfJobServer(
                ticket.plan, ticket.inputs, { DocumentToolPack.open(context, it) },
                ticket::progress, ticket::pendingOutputs, ticket::fail,
                nativeOcr = PdfNativeOcr.create(context, selectedOcr),
                afterTerminalResponse = { terminal ->
                    coordinator.terminalAcknowledged(when (terminal) {
                        AssistantPdfJobServer.TerminalResponse.SUCCESS -> InlineDocumentCoordinator.Terminal.SUCCESS
                        AssistantPdfJobServer.TerminalResponse.ENGINE_FAILURE -> InlineDocumentCoordinator.Terminal.ENGINE_FAILURE
                        AssistantPdfJobServer.TerminalResponse.USER_CANCELLED -> InlineDocumentCoordinator.Terminal.USER_CANCELLED
                    })
                },
                visual = visualPage,
                onStartup = { activeTrace?.record(it) },
            )
            val activeServer = requireNotNull(server)
            gate = GeckoDocumentRuntime.gate(requireNotNull(runtime))
            val contained = InlineDocumentStartup.start(
                mayProceed = coordinator::mayLoad,
                openOwnedBlank = { openBlankSession(requireNotNull(runtime), activeServer.entryUrl) },
                arm = {
                    requireNotNull(gate).arm("http://${activeServer.authority}", generation, activeServer.assetAccess, coordinator)
                        .also { if (it) startupTrace?.record(RippleDocStartup.Event.GATE_ACK) }
                },
                loadAfterArm = { loadOwnedEntry(activeServer.entryUrl) },
            )
            if (!contained) {
                coordinator.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
                return@run
            }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Runtime/server/port/permission setup is containment, never fallback eligibility.
                coordinator.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
            }
        }
        coroutineContext.ensureActive()
        // The caller additionally checks this immutable ticket/Activity/chat owner at publication.
        when {
            !ownerAvailable() -> ticket.cancel()
            outcome == InlineDocumentCoordinator.Outcome.Success -> ticket.browserReturned(Uri.parse(ticket.returnUrl))
            outcome == InlineDocumentCoordinator.Outcome.EngineFailure -> ticket.unavailable("This local conversion engine could not finish. Your original files are unchanged.")
            outcome == InlineDocumentCoordinator.Outcome.CleanupBlocked -> ticket.cancel("Document processing stopped because its private engine could not finish closing. Your original files are unchanged.")
            outcome == InlineDocumentCoordinator.Outcome.Canceled(InlineDocumentCoordinator.Cancellation.DEADLINE) ->
                ticket.cancel("Document processing timed out. Your original files are unchanged. Try a smaller file or different options.")
            else -> ticket.cancel()
        }
    }

    fun cancel() { if (::coordinator.isInitialized) coordinator.cancel() }

    // Opening a blank Gecko window completes startup notifications for a retained APP_STARTUP
    // extension. Every navigation remains denied until the exact current request gate ACKs.
    private fun openBlankSession(engine: GeckoRuntime, entry: String) {
        if (revoked || !coordinator.mayLoad()) return
        val created = GeckoSession(GeckoSessionSettings.Builder().usePrivateMode(true).contextId(generation).build())
        session = created
        created.setNavigationDelegate(object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(source: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                if (source !== session || revoked || !entryEnabled) return GeckoResult.fromValue(AllowOrDeny.DENY)
                if (request.uri == ticket.returnUrl) {
                    ownedReturnObserved = true
                    coordinator.ownedReturn(request.uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return GeckoResult.fromValue(if (coordinator.mayLoad() && request.uri == entry) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
            override fun onSubframeLoadRequest(source: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                val origin = server?.let { "http://${it.authority}" }
                val allowed = source === session && !revoked && entryEnabled && coordinator.mayLoad() && origin != null &&
                    visualPage?.permitsFrame(origin, request.uri) == true
                return GeckoResult.fromValue(if (allowed) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
            override fun onNewSession(source: GeckoSession, uri: String): GeckoResult<GeckoSession> = GeckoResult.fromValue(null)
            override fun onLoadError(source: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (source === session && !revoked && !ownedReturnObserved) coordinator.rendererFailed()
                return null
            }
        })
        startupTrace?.let { trace ->
            created.setProgressDelegate(object : GeckoSession.ProgressDelegate {
                private var entryStarted = false
                override fun onPageStart(source: GeckoSession, url: String) {
                    if (source === session && !revoked && coordinator.mayLoad() && url == entry) {
                        entryStarted = true
                        trace.record(RippleDocStartup.Event.PAGE_STARTED)
                    }
                }
                override fun onPageStop(source: GeckoSession, success: Boolean) {
                    if (entryStarted && source === session && !revoked && coordinator.mayLoad()) {
                        trace.record(if (success) RippleDocStartup.Event.PAGE_STOPPED_SUCCESS
                            else RippleDocStartup.Event.PAGE_STOPPED_FAILURE)
                    }
                }
            })
        }
        created.setPermissionDelegate(object : GeckoSession.PermissionDelegate {
            override fun onAndroidPermissionsRequest(source: GeckoSession, permissions: Array<out String>?, callback: GeckoSession.PermissionDelegate.Callback) = callback.reject()
            override fun onContentPermissionRequest(source: GeckoSession, permission: GeckoSession.PermissionDelegate.ContentPermission) = GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
            override fun onMediaPermissionRequest(source: GeckoSession, uri: String, video: Array<out GeckoSession.PermissionDelegate.MediaSource>?, audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?, callback: GeckoSession.PermissionDelegate.MediaCallback) = callback.reject()
        })
        created.setPrintDelegate(InlinePdfVisualPrintPolicy)
        created.setPromptDelegate(object : GeckoSession.PromptDelegate {}) // Public defaults dismiss unsupported prompts.
        created.setContentDelegate(object : GeckoSession.ContentDelegate {
            // Paint can be a background/compositor milestone; it never proves editor JS readiness.
            private fun paint(source: GeckoSession, event: RippleDocStartup.Event) {
                if (source === session && entryEnabled && !revoked && coordinator.mayLoad())
                    startupTrace?.record(event)
            }
            override fun onFirstComposite(source: GeckoSession) = paint(source, RippleDocStartup.Event.FIRST_COMPOSITE)
            override fun onFirstContentfulPaint(source: GeckoSession) = paint(source, RippleDocStartup.Event.FIRST_CONTENTFUL_PAINT)
            override fun onPaintStatusReset(source: GeckoSession) = paint(source, RippleDocStartup.Event.PAINT_STATUS_RESET)
            override fun onCloseRequest(source: GeckoSession) { if (source === session) coordinator.rendererClosed() }
            override fun onCrash(source: GeckoSession) { if (source === session) coordinator.rendererFailed() }
            override fun onKill(source: GeckoSession) { if (source === session) coordinator.rendererFailed() }
            override fun onExternalResponse(source: GeckoSession, response: WebResponse) {
                runCatching { response.body?.close() }
                if (source === session && !revoked) coordinator.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
            }
        })
        if (!coordinator.mayLoad()) { session = null; created.close(); return }
        if (visual == null) {
            val drawing = InlineDocumentOffscreenDisplay.forSession(created,
                ownerAvailable = { created === session && !revoked && coordinator.mayLoad() },
                failed = { coordinator.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL) })
            offscreenDisplay = drawing // Coordinator owns partial setup before allocation.
            if (!drawing.attach()) {
                coordinator.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
                return
            }
        }
        if (!coordinator.mayLoad()) return // Owned resources close in coordinator teardown.
        created.open(engine)
        created.setActive(true)
    }

    private fun loadOwnedEntry(entry: String) {
        val created = session ?: throw IOException("Document renderer did not open")
        if (revoked || !coordinator.mayLoad()) return
        entryEnabled = true
        if (visual != null) onVisualSession(ticket.id, created)
        if (created === session && !revoked && coordinator.mayLoad()) {
            startupTrace?.record(RippleDocStartup.Event.ENTRY_REQUESTED)
            created.loadUri(entry)
        }
    }

}
