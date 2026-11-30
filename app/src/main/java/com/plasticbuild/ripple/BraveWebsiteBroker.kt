package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A status projection only; it grants no website, consent or history capability. */
internal enum class BraveWebsiteProgressPhase(val message: String) {
    PREPARING("Preparing Brave AI website request..."),
    REVIEW("Waiting for your Brave AI website review..."),
    READING("Loading and reading Brave AI website...");
}

internal class BraveWebsiteProgress(private val changed: (BraveWebsiteProgressPhase) -> Unit) :
    AbstractCoroutineContextElement(Key) {
    fun report(phase: BraveWebsiteProgressPhase) = changed(phase)
    companion object Key : CoroutineContext.Key<BraveWebsiteProgress>
}

/** A live conversation capability. Headless/background callers cannot create a browser or inherit permission. */
internal class BraveWebsiteRequests(val send: suspend (String, List<BraveVisibleMessage>, BraveWebsitePurpose, () -> Unit) -> BraveWebsiteReply) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteRequests> {
        suspend fun request(query: String, history: List<BraveVisibleMessage>, purpose: BraveWebsitePurpose,
            recheck: () -> Unit = {}): BraveWebsiteReply =
            (currentCoroutineContext()[Key] ?: throw IOException("Open this request in Ripple chat to use the Brave AI website.")).send(query, history, purpose, recheck)
    }
}

/** Capability installed only by a visible text-send path, never by background research/tasking. */
internal class BraveWebsiteTextSend private constructor() : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteTextSend> {
        suspend fun <T> run(block: suspend () -> T): T = withContext(BraveWebsiteTextSend()) { block() }
    }
}

internal class BraveWebsiteBroker(private val context: Context, val ghost: Boolean,
    private val directScreenRequests: Boolean = false,
    private val referencePageFactory: ((Context, BraveWebsiteBroker, Request) -> BraveOwnedReferencePhotoPage)? = null,
    private val active: () -> Boolean) {
    internal class Request(val query: String, val history: List<BraveVisibleMessage>, val purpose: BraveWebsitePurpose,
        val tools: Set<BraveToolName>, val recheck: () -> Unit, val toolCatalog: String = "",
        val automaticConsentRevision: Long? = null, val imageUpload: DirectImageUpload? = null,
        internal val progress: BraveWebsiteProgress? = null,
        internal val captureConsent: BraveWebsiteCaptureConsent? = null,
        /** The no-ask visible text send may carry this chat's bounded [history]; set only for non-Ghost ANSWER text. */
        val automaticHistory: Boolean = false,
        /** The visible chat turn's existing background-reply lease, captured at creation; never granted here. */
        internal val background: BackgroundResponsePermit? = null,
        /** Immutable relevant notes captured only under the user's Brave sharing preference. */
        internal val savedMemory: BraveWebsiteMemory.Reference? = null,
        internal val directScreenSend: Boolean = false,
        /** Pressing Send to this chat's named provider authorizes this text, not helper work or history. */
        internal val directTextSend: Boolean = false,
        /** Admitted before catalog IO while this explicit Send still had its foreground host. */
        internal val acceptedTextContinuation: BraveTextSendContinuation? = null,
        /** Set only by the private retained-photo callback; ordinary ANSWER callers cannot attach an image. */
        val referencePhoto: Boolean = false) {
        val result = CompletableDeferred<BraveWebsiteReply>()
        /** True only while an approved text reply is reading with its host paused under [background]. */
        @Volatile internal var backgrounded = false
        /** Once continuation uses a lease, resuming cannot revive an expired lease. */
        @Volatile internal var backgroundLeaseClaimed = false
        internal var ownedTextPage: BraveOwnedTextPage? = null
        internal var ownedTextPageAttempted = false
        internal var ownedReferencePage: BraveOwnedReferencePhotoPage? = null
        internal var ownedReferencePageAttempted = false
        internal var textDelivery = BraveTextDelivery.GET; private set
        internal val textForm = BraveTextFormState()
        var prompt by mutableStateOf<String?>(null); private set
        var sessionId: String? = null; private set
        var manual by mutableStateOf(false); private set
        var imageSubmitted by mutableStateOf(false); private set
        var automaticPaused by mutableStateOf(false); private set
        internal fun pauseAutomatic(value: Boolean) { automaticPaused = value }
        internal fun imageSubmitted() { imageSubmitted = true }
        var error by mutableStateOf<String?>(null); private set
        internal fun approved(prompt: String, sessionId: String) {
            textDelivery = BraveTextDeliveryPolicy.choose(prompt, imageUpload != null)
            this.sessionId = sessionId; this.prompt = prompt; error = null
        }
        internal fun manual(value: Boolean) { manual = value }
        internal fun error(value: String?) { error = value }
    }
    var pending by mutableStateOf<Request?>(null); private set
    var toolProposal by mutableStateOf<BraveToolRequest?>(null); private set
    /** The one visible window that mounts this broker's page; null is the creating screen's default host.
     * A window that covers its creator (whole-screen translation over CTS) claims it so a paused,
     * covered host can never own or cancel a request that the visible window started. */
    var hostOwner by mutableStateOf<Any?>(null); private set
    fun hostedBy(owner: Any?): Boolean = hostOwner === owner
    // A default owner is null for every ordinary chat host. The mount token, not
    // that owner alone, distinguishes an outgoing composition from its replacement.
    private var hostMount by mutableStateOf<Any?>(null)
    private var ownedTextPages = false
    /** Enabled by the actual UI once; no Activity, host closure or View is retained here. */
    internal fun enableOwnedTextPages() {
        ownedTextPages = true
        ensureOwnedReferencePage()
        pending?.takeIf { !it.referencePhoto && it.ownedTextPage == null && BraveOwnedTextPage.eligible(this, it) }?.let { runCatching { ownTextPage(it) } }
    }
    private fun ownTextPage(request: Request) {
        if (request.ownedTextPageAttempted) return
        request.ownedTextPageAttempted = true // No fallback page or second load after partial initialization.
        try { request.ownedTextPage = BraveOwnedTextPage(context, this, request) }
        catch (failure: Throwable) {
            request.result.completeExceptionally(IOException("Brave AI's private page could not start. Nothing was resent.", failure))
            throw failure
        }
    }
    /** The first real resumed mount can finish ownership admission for an already approved Reference.
     * The UI never mounts a legacy fallback page for this automatic request while admission is pending. */
    internal fun ensureOwnedReferencePage() {
        val request = pending ?: return
        if (ownedTextPages && request.referencePhoto && request.directTextSend && request.prompt != null &&
            !request.ownedReferencePageAttempted && referenceCreationMount(request) != null)
            runCatching { ownReferencePage(request) }
    }
    /** Creation capability only: this exact resumed mount never grants background uploading. */
    internal fun referenceCreationMount(request: Request): Any? = hostMount?.takeIf {
        !hostInBackground && request.referencePhoto && request.directTextSend && request.captureConsent != null &&
            request.purpose == BraveWebsitePurpose.ANSWER && !request.manual && !request.automaticPaused &&
            request.error == null && current(request)
    }
    internal fun referenceMountCurrent(token: Any): Boolean = hostMount === token && !hostInBackground
    private fun ownReferencePage(request: Request) {
        if (request.ownedReferencePageAttempted) return
        request.ownedReferencePageAttempted = true
        try { request.ownedReferencePage = referencePageFactory?.invoke(context, this, request)
            ?: BraveOwnedReferencePhotoPage(context, this, request) }
        catch (failure: Throwable) {
            request.result.completeExceptionally(IOException("Brave AI's photo page could not start. Nothing was resent.", failure))
            throw failure
        }
    }
    internal fun registerHostMount(owner: Any?, token: Any): Boolean {
        if (!hostedBy(owner)) return false
        hostMount = token
        return true
    }
    internal fun hostMountCurrent(owner: Any?, token: Any): Boolean = hostMount === token && hostedBy(owner)
    internal fun hasHostMount(owner: Any?): Boolean = hostMount != null && hostedBy(owner)
    internal fun unregisterHostMount(owner: Any?, token: Any) {
        if (hostMountCurrent(owner, token)) hostMount = null
    }
    fun claimHost(owner: Any) { if (hostOwner !== owner) { pending?.let(::hostPaused); hostMount = null; hostOwner = owner; hostInBackground = false } }
    fun releaseHost(owner: Any) { if (hostOwner === owner) { cancel(); hostMount = null; hostOwner = null } }
    /** Build 60: the mounted host has left the foreground (paused/stopped). No new website request may start. */
    var hostInBackground = false; private set
    fun hostLeftForeground() { hostInBackground = true }
    fun hostReturned(request: Request? = null) { hostInBackground = false; request?.backgrounded = false }

    /**
     * Build 60: an already approved, automatic (not opened/manual), non-Ghost text reply may keep reading while its
     * host is paused, but only inside the visible turn's existing [BackgroundResponsePermit] and its deadline.
     * Image uploads, reviews awaiting approval, challenges/attention, tool execution and new sends never qualify.
     */
    fun backgroundEligible(request: Request): Boolean = !ghost && pending === request && (request.imageUpload == null ||
        request.referencePhoto && request.ownedReferencePage?.mayRetain() == true) &&
        request.purpose == BraveWebsitePurpose.ANSWER &&
        request.prompt != null && !request.manual && !request.automaticPaused && request.error == null &&
        (request.textDelivery != BraveTextDelivery.FORM || request.textForm.activated) &&
        request.background?.active() == true && current(request)
    /** Marks [request] as continuing in the background; false means the host must cancel it as a pause. */
    fun continueInBackground(request: Request): Boolean {
        if (!backgroundEligible(request)) return false
        request.backgrounded = true
        request.backgroundLeaseClaimed = true
        return true
    }
    private var reviewNext = false
    /** One native menu action requests an exact preview; it never shares history itself. */
    fun reviewNextSend() { reviewNext = true }

    fun availableTools(): Set<BraveToolName> = buildSet {
        add(BraveToolName.PDF)
        if (LocalUtilitySettings.enabled(context)) addAll(setOf(BraveToolName.TEXT, BraveToolName.FILE, BraveToolName.IMAGE))
    }
    val requests = BraveWebsiteRequests { query, history, purpose, recheck -> request(query, history, purpose, recheck) }
    val imageRequests = BraveWebsiteImageRequests { query, image, recheck ->
        try { request(query, emptyList(), BraveWebsitePurpose.CAPTURE_IMAGE, recheck, image) } finally { image.close() }
    }
    /** A visible chat turn's one latest photo. Earlier visible text follows the same rules as a text send. */
    val photoRequests = BraveWebsitePhotoRequests { query, history, image, recheck ->
        try { request(query, history, BraveWebsitePurpose.CHAT_PHOTO, recheck, image) } finally { image.close() }
    }

    val referencePhotoRequests = BraveWebsiteReferencePhotoRequests { query, history, image, recheck ->
        try { request(query, history, BraveWebsitePurpose.ANSWER, recheck, image, referencePhoto = true) } finally { image.close() }
    }

    private suspend fun request(query: String, history: List<BraveVisibleMessage>, purpose: BraveWebsitePurpose,
        recheck: () -> Unit, image: DirectImageUpload? = null, referencePhoto: Boolean = false): BraveWebsiteReply = withContext(Dispatchers.Main.immediate) {
        ensureActive(); checkAvailable(); recheck()
        if (pending != null) throw IOException("Finish or cancel the current Brave AI website request first.")
        // A call begun while hidden cannot inherit a prior turn's permission.
        if (hostInBackground) throw IOException("Open Ripple to start an Brave AI website request. Nothing was sent.")
        val background = currentCoroutineContext()[BackgroundResponsePermit]
        val acceptedTextContinuation = BraveTextSendContinuation.capture(ownedTextPages, ghost, reviewNext, image != null,
            purpose, currentCoroutineContext()[BraveWebsiteTextSend] != null, background)
        val tools = if (purpose == BraveWebsitePurpose.ANSWER) availableTools() else emptySet()
        // Detail selection only; unknown attachment state and any tool intent keep the full catalog.
        val turnAttachments = currentCoroutineContext()[BraveWebsiteTurnAttachments]?.present
        val catalog = if (tools.isEmpty()) "" else withContext(Dispatchers.IO) { BraveWebsiteToolCatalog.select(context, tools, query, history, turnAttachments) }
        ensureActive(); checkAvailable(); recheck()
        // Only this already-admitted visible text Send may finish preparation after its host paused.
        if (hostInBackground && acceptedTextContinuation?.active() != true)
            throw IOException("Open Ripple to start an Brave AI website request. Nothing was sent.")
        if (pending != null) throw IOException("Finish or cancel the current Brave AI website request first.")
        if (referencePhoto && (purpose != BraveWebsitePurpose.ANSWER || image == null))
            throw IOException("This photo context does not belong to a visible answer request.")
        if (image != null && (ghost || purpose !in BraveWebsiteBroker.imagePurposes && !referencePhoto || image.engineName != AskBraveBrowser.NAME))
            throw IOException("Original crops cannot be uploaded from Ghost or unrelated requests.")
        if (image == null && purpose in BraveWebsiteBroker.imagePurposes) throw IOException("This photo request has no prepared photo. Nothing was sent.")
        val captureConsent = if (image != null) currentCoroutineContext()[BraveWebsiteCaptureConsent]?.claim(image) else null
        if (referencePhoto && captureConsent == null)
            throw IOException("This photo context needs the current request's resolved media choice. Nothing was uploaded.")
        BraveWebsiteMemory.withReference(context, query, ghost, purpose,
            userSend = if (image == null) currentCoroutineContext()[BraveWebsiteTextSend] != null
                else (purpose == BraveWebsitePurpose.CHAT_PHOTO || referencePhoto) && captureConsent != null) { savedMemory ->
        // Selecting Ask Brave in Circle to Search is already an explicit send. A photo
        // still needs its exact, resolved media capability; this grants no background send.
        val directScreen = directScreenRequests &&
            (image == null && (purpose == BraveWebsitePurpose.SCREEN_TEXT || purpose == BraveWebsitePurpose.ANSWER &&
                currentCoroutineContext()[BraveWebsiteInitialScreenTurn]?.initial == true) &&
                currentCoroutineContext()[BraveWebsiteTextSend] != null ||
                image != null && purpose == BraveWebsitePurpose.CAPTURE_IMAGE && captureConsent != null)
        val directText = (image == null || referencePhoto) && purpose == BraveWebsitePurpose.ANSWER &&
            currentCoroutineContext()[BraveWebsiteTextSend] != null
        val automatic = !ghost && !reviewNext && (directScreen || directText || !AssistantHelpSettings.askBeforeOnline(context)) &&
            (if (image == null) currentCoroutineContext()[BraveWebsiteTextSend] != null else captureConsent != null)
        reviewNext = false
        // Only the live no-ask visible text send continues the active chat. Helpers, Ghost, images and
        // non-answer purposes never gain automatic history.
        val activeHistory = automatic && !directScreen && !AssistantHelpSettings.askBeforeOnline(context) &&
            (image == null && purpose == BraveWebsitePurpose.ANSWER ||
            image != null && (purpose == BraveWebsitePurpose.CHAT_PHOTO || referencePhoto))
        // Tool selection and memory relevance use only the genuine user query. The
        // reviewable outgoing copy carries the accepted turn's optional answer style.
        val answerStyle = if (purpose in setOf(BraveWebsitePurpose.ANSWER, BraveWebsitePurpose.CAPTURE_IMAGE,
            BraveWebsitePurpose.CHAT_PHOTO)) currentCoroutineContext()[WebsiteFinalAnswerStyle]?.text.orEmpty() else ""
        val outgoingQuery = WebsiteFinalAnswerStyle.append(query, answerStyle)
        val shared: List<BraveVisibleMessage> = when {
            purpose == BraveWebsitePurpose.TASKING || purpose == BraveWebsitePurpose.RESEARCH -> emptyList()
            activeHistory -> try {
                BraveWebsiteContract.automaticHistory(outgoingQuery, history, purpose, BraveWebsitePromptSettings.get(context), tools, catalog,
                    savedMemory?.text.orEmpty(), referencePhoto = referencePhoto)
            } catch (invalid: IllegalArgumentException) {
                throw IOException(invalid.message ?: "This Brave AI request could not be prepared. Nothing was sent.")
            }
            else -> history.toList()
        }
        val request = Request(outgoingQuery, shared, purpose,
            tools, recheck, catalog, if (automatic) AssistantHelpSettings.consentRevision(context) else null, image,
            currentCoroutineContext()[BraveWebsiteProgress], captureConsent, automaticHistory = activeHistory,
            background = background, savedMemory = savedMemory,
            directScreenSend = directScreen, directTextSend = automatic && directText,
            acceptedTextContinuation = acceptedTextContinuation.takeIf { automatic && directText }, referencePhoto = referencePhoto)
        pending = request; toolProposal = null
        try {
            // No-ask sends current text with this chat's bounded visible history, or only the exact crop
            // already authorized by the media boundary.
            if (automatic) approve(request, includeHistory = request.automaticHistory)
            if (request.prompt == null) request.progress?.report(BraveWebsiteProgressPhase.REVIEW)
            // Build 60: an unanswered page is a visible failure, never a silent cancellation that
            // callers could quietly repeat. The finally block below retires the page and its session.
            val reply = try { withTimeout(REPLY_TIMEOUT_MS) { request.result.await() } }
                catch (expired: TimeoutCancellationException) { throw BraveWebsiteTimeout() }
            ensureActive(); checkAvailable(); recheck(); requireAutomaticPolicy(request)
            if (purpose == BraveWebsitePurpose.ANSWER) toolProposal = BraveWebsiteToolRequests.parse(reply.text)
            reply
        } finally {
            if (pending === request) pending = null
            request.ownedTextPage?.close(); request.ownedTextPage = null
            request.ownedReferencePage?.close(); request.ownedReferencePage = null
            // Native website turns never inherit a retained website conversation or cookie jar.
            // The ordinary chat's linked-page browser profile is unaffected.
            BrowserPrivacy.closeGhostSession(request.sessionId)
            request.imageUpload?.close()
        }
        }
    }

    fun preview(request: Request, includeHistory: Boolean): String {
        request.savedMemory?.requireCurrent()
        return BraveWebsiteContract.prompt(request.query, request.history,
            includeHistory, ghost, request.purpose, BraveWebsitePromptSettings.get(context), request.tools, request.toolCatalog,
            request.savedMemory?.text.orEmpty(), referencePhoto = request.referencePhoto)
    }

    fun approve(request: Request, includeHistory: Boolean) {
        if (pending !== request || request.result.isCompleted || request.prompt != null) return
        try {
            checkAvailable(); request.recheck()
            if (hostInBackground && !(request.acceptedTextContinuation?.active() == true && request.directTextSend))
                throw IOException("Open Ripple to approve this Brave AI request. Nothing was sent.")
            requireAutomaticPolicy(request)
            require(request.imageUpload == null || !includeHistory || request.purpose == BraveWebsitePurpose.CHAT_PHOTO || request.referencePhoto) { "Image searches send the selected crop and current question only." }
            require(request.automaticConsentRevision == null || !includeHistory || request.automaticHistory) { "Review prior history separately before sharing it." }
            val prompt = preview(request, includeHistory)
            if (hostInBackground && BraveTextDeliveryPolicy.choose(prompt, request.imageUpload != null) != BraveTextDelivery.GET)
                throw IOException("Open Ripple to submit this longer Brave AI message. Nothing was sent.")
            val token = BrowserPrivacy.openGhostSession()
            if (!BrowserPrivacy.isSessionActive(token)) throw IOException("This chat has closed.")
            if (!BrowserPrivacy.isGhostSession(token)) throw IOException("A temporary website profile is unavailable. Nothing was sent.")
            request.approved(prompt, token)
            if (hostInBackground && !continueInBackground(request)) throw IOException("The accepted background reply expired. Nothing was resent.")
            if (ownedTextPages && request.referencePhoto && request.directTextSend) ownReferencePage(request)
            else if (ownedTextPages && BraveOwnedTextPage.eligible(this, request)) ownTextPage(request)
        } catch (failure: Exception) {
            request.error(failure.message ?: "The request could not be prepared. Nothing was sent.")
            // A hidden accepted turn cannot wait for a dialog it cannot show, nor retry a submit.
            if (hostInBackground && request.acceptedTextContinuation != null) request.result.completeExceptionally(failure)
        }
        if (request.prompt != null) request.progress?.report(BraveWebsiteProgressPhase.READING)
    }
    fun current(request: Request): Boolean = pending === request && !request.result.isCompleted && active() &&
        request.prompt != null && BrowserPrivacy.isSessionActive(request.sessionId) &&
        // A backgrounded read lives only as long as its turn's background lease.
        (!request.backgroundLeaseClaimed || request.background?.active() == true) &&
        runCatching { request.recheck(); requireAutomaticPolicy(request) }.isSuccess
    fun openWebsite(request: Request) { if (current(request) && !request.backgrounded) {
        if (request.textDelivery == BraveTextDelivery.FORM) request.textForm.useManualReadingOnly()
        request.ownedReferencePage?.revokeRetention()
        request.manual(true)
    } }
    fun returnToChat(request: Request) {
        if (!current(request)) return
        request.manual(false); request.pauseAutomatic(false)
        if (request.textDelivery == BraveTextDelivery.FORM && request.textForm.manualReadingOnly && !request.textForm.activated) {
            fail(request, "This manually opened Brave AI page could not be read automatically. Start a new request if needed; nothing was resent.")
            return
        }
        if (request.imageUpload != null) request.imageSubmitted()
        request.ownedReferencePage?.foregroundReading()
    }
    fun cancel(request: Request? = pending) {
        if (request != null && pending === request) request.result.completeExceptionally(CancellationException("Brave AI website request canceled"))
    }
    /** The visible host paused or left composition. Only this cancellation may later be restarted by that host. */
    fun hostPaused(request: Request) {
        if (pending === request) {
            if (request.textDelivery == BraveTextDelivery.FORM && request.prompt != null)
                request.result.completeExceptionally(IOException("Brave AI's request page paused. Retry explicitly; nothing was resent."))
            else request.result.completeExceptionally(BraveWebsiteHostPaused())
        }
    }
    internal fun attention(request: Request, message: String) {
        if (!current(request)) return
        // A challenge cannot be shown or answered while the host is in the background: end the read visibly.
        request.ownedReferencePage?.revokeRetention()
        if (request.backgrounded) { fail(request, "Brave AI needs attention in its page. Open Ripple and Retry; nothing more was sent."); return }
        request.pauseAutomatic(true); request.error(message)
    }
    fun fail(request: Request, message: String) {
        if (pending === request) request.result.completeExceptionally(IOException(message))
    }
    fun accept(request: Request, reply: BraveWebsiteReply) {
        if (current(request) && !request.manual && !request.automaticPaused && (request.imageUpload == null || request.imageSubmitted)) request.result.complete(reply)
    }
    internal fun imageSubmitted(request: Request) { if (current(request) && request.imageUpload != null && !request.manual) request.imageSubmitted() }
    fun clearProposal(expected: BraveToolRequest) { if (toolProposal === expected) toolProposal = null }
    fun clearTransient() { cancel(); toolProposal = null }
    private fun requireAutomaticPolicy(request: Request) {
        request.savedMemory?.requireCurrent()
        request.captureConsent?.requireCurrent(requireNotNull(request.imageUpload))
        request.automaticConsentRevision?.let { revision ->
            if (ghost || !request.directScreenSend && !request.directTextSend && AssistantHelpSettings.askBeforeOnline(context) || AssistantHelpSettings.consentRevision(context) != revision)
                throw CancellationException("Online approval settings changed. Send again to use the current choice.")
        }
    }
    private fun checkAvailable() { if (!active()) throw CancellationException("This chat has closed or changed workspace") }
    companion object {
        /** Ordinary image purposes; retained ANSWER photos also need the private callback and fresh media grant. */
        val imagePurposes = setOf(BraveWebsitePurpose.CAPTURE_IMAGE, BraveWebsitePurpose.CHAT_PHOTO)
        const val REPLY_TIMEOUT_MS = 120_000L
    }
}

/** The page's host paused or left; distinct from Stop, a declined review, a timeout or an error. */
internal class BraveWebsiteHostPaused : CancellationException("Brave AI website paused with its window")
/** No answer within [BraveWebsiteBroker.REPLY_TIMEOUT_MS]; an ordinary visible failure. */
internal class BraveWebsiteTimeout : IOException("Brave AI did not answer in time. Nothing more was sent; local results are shown. Retry to ask again.")
