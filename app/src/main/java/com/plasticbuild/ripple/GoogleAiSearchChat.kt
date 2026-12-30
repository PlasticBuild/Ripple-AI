package com.plasticbuild.ripple

import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.plasticbuild.ripple.ui.SearchBrowser
import com.plasticbuild.ripple.ui.ChatComposerOverlayLayout
import com.plasticbuild.ripple.ui.LocalComposerMenuOpen
import com.plasticbuild.ripple.ui.composerEditorHeightLimit
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.classicGlassDepth
import com.plasticbuild.ripple.ui.theme.interfaceShape
import com.plasticbuild.ripple.ui.theme.interfaceSurface
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Ephemeral owner for one selected capture. Google, rather than another model, writes every answer. */
internal class GoogleAiSearchState(internal val requestPolicy: GoogleRequestPolicy = GoogleRequestPolicy()) {
    private val providerObservation = GoogleCtsProviderObservation()
    internal val backgroundPreparationOperation = Any()
    private var providerEventsActive = true
    internal fun retireProviderOwner() { providerEventsActive = false }
    /** Closed process-local progress; never stores page contents, URLs or account details. */
    internal enum class WebsiteProgress(val detail: String) {
        HOST_NOT_MOUNTED("browser host did not mount"), VIEW_WAIT("browser view was not ready"),
        HOST_INACTIVE("browser host was not active"), PROFILE_RETIRED("browser session ended"),
        PAGE_LOADING("browser page did not finish opening"), UNSUPPORTED_PAGE("page was unsupported"),
        READING("page reader did not finish"), READER_WAITING("page controls were not ready"),
        ATTENTION("page required attention"), ANSWER_GENERATING("page reported an unfinished answer"),
        AWAITING_REPLY("submitted answer was not complete"), INTENT_MISSING("accepted message was no longer pending"),
        DISPATCH_HELD("accepted message was held"), PRIOR_ANSWER("prior answer had not changed"),
        READY_TO_FILL("message entry was ready"), FILLING("message entry was not acknowledged"),
        FILLED("message was entered"), READY_TO_SEND("Send was ready"),
        WAITING_FOR_SEND("Send button was still becoming ready"),
        SUBMITTING("Send was not acknowledged"), SUBMITTED("Send was acknowledged"),
        PROVIDER_WAIT("request admission was waiting"), MANUAL_REVIEW("manual page review was required")
    }
    // Deliberately not Compose state: progress tracking must not trigger per-poll recomposition.
    internal var websiteProgress by mutableStateOf(WebsiteProgress.HOST_NOT_MOUNTED)
    internal var providerWaitRevision by mutableIntStateOf(0); private set
    internal var websiteReviewPaused by mutableStateOf(false); private set
    private var websiteReviewStarted: Long? = null
    private var directUploadProgress by mutableStateOf<Pair<String, GoogleDirectUploadProtocol.Snapshot>?>(null)

    internal fun providerMayRequest(): Boolean {
        providerWaitRevision // Observe accepted HTTP holds without retaining page data.
        return providerEventsActive && requestPolicy.mayStart()
    }
    internal fun claimProviderRequest(): Boolean {
        if (!providerEventsActive || !requestPolicy.claimRequest()) return false
        providerWaitRevision++
        return true
    }
    internal fun claimBackgroundPreparation(operation: Any): Boolean {
        if (!providerEventsActive || !requestPolicy.claimBackground(operation)) return false
        providerWaitRevision++
        return true
    }
    internal fun observeSharedServerWait(epoch: Long = revision): Boolean {
        if (!providerEventsActive || revision != epoch || requestPolicy.serverRemainingMillis() <= 0 ||
            error == GoogleWebsitePageFailure.RATE_LIMITED.message) return false
        error = GoogleWebsitePageFailure.RATE_LIMITED.message
        holdQueue(requireNotNull(error)); cancelPending(epoch, suspendImages = true)
        providerWaitRevision++
        return true
    }
    internal fun providerHttpFailure(epoch: Long, event: Any, status: Int, retryAfter: String?): Boolean {
        if (!providerEventsActive || revision != epoch || !requestPolicy.observeHttpFailure(event, status, retryAfter)) return false
        providerWaitRevision++
        error = GoogleWebsitePageFailure.RATE_LIMITED.message
        holdQueue(requireNotNull(error)); cancelPending(epoch, suspendImages = true)
        return true
    }
    /** Suspend only this live website owner; no accepted or uncertain Send is recreated. */
    internal fun pauseWebsiteForReview(epoch: Long = revision, now: Long = System.nanoTime() / 1_000_000L): Boolean {
        if (revision != epoch) return false
        if (!websiteReviewPaused) {
            websiteReviewPaused = true; websiteReviewStarted = now
            cancelPending(epoch, suspendImages = true)
        }
        return true
    }
    internal fun resumeWebsiteObservation(epoch: Long = revision, now: Long = System.nanoTime() / 1_000_000L): Boolean {
        if (revision != epoch || !websiteReviewPaused) return false
        val duration = websiteReviewStarted?.let { (now - it).coerceAtLeast(0L) } ?: 0L
        awaitingSince = awaitingSince?.let { if (duration > Long.MAX_VALUE - it) Long.MAX_VALUE else it + duration }
        websiteReviewStarted = null; websiteReviewPaused = false
        return true
    }
    internal fun resumeWebsitePhotoPreparation(intentId: String): Boolean {
        if (switchHold != null || unsettledInitial != null || pending != null || interruptedContext != null ||
            awaitingAnswer || responding || websiteAcknowledged(intentId)) return false
        parked = false // Existing queued messages remain held; this does not dispatch them.
        error = null
        return resumeWebsiteObservation()
    }
    internal fun canReviewHeldWebsiteText(intentId: String): Boolean = interruptedContext?.let {
        switchHold == null && unsettledInitial == null && dispatchPermitted && it.intentId == intentId &&
            it.delivery !in setOf(Delivery.UNKNOWN, Delivery.SUBMITTING)
    } == true
    internal fun reviewedWebsiteReady(epoch: Long, value: GoogleAiPage.Observation, sameDocument: Boolean): Boolean {
        if (revision != epoch || !sameDocument || value.state != "ready" || !value.complete ||
            value.attentionReason.isNotEmpty() || !value.document.isFinite() || value.document <= 0 ||
            !dispatchPermitted || switchHold != null || !providerMayRequest()) return false
        return true
    }
    internal fun observeReviewedWebsiteResponse(intentId: String, epoch: Long, value: GoogleAiPage.Observation, sameDocument: Boolean): Boolean {
        if (!reviewedWebsiteReady(epoch, value, sameDocument) || !websiteAcknowledged(intentId)) return false
        if (error in setOf(GoogleWebsitePageFailure.VERIFICATION.message, GoogleWebsitePageFailure.RATE_LIMITED.message,
                GoogleWebsitePageFailure.SCRIPT_TIMEOUT.message,
                "Google's page did not respond. Open it to check the conversation; accepted messages are held for review.")) error = null
        observeAnswer(value); resumeWebsiteObservation(epoch)
        return true
    }
    private var stoppedUploadIdentity by mutableStateOf<String?>(null)
    /** Data-only ownership: the view token is an opaque nonce, never a retained WebView. */
    internal data class VerificationPhotoOwner(val identity: String, val captureRevision: Int,
        val browserSession: String, val viewToken: Any, val epoch: Long)
    private var verificationPause: VerificationPhotoOwner? = null
    private var verificationReturn: VerificationPhotoOwner? = null
    private var verificationPriorAnswer: AnswerKey? = null
    private var verificationTextOwner by mutableStateOf<VerificationPhotoOwner?>(null)
    private var verificationTextAfterSequence = Long.MAX_VALUE
    private val imageStoppedMessage = "Image preparation stopped. Your draft is kept; review any accepted message before sending again."
    private val sendAcknowledgementWarning =
        "Google's Send acknowledgement did not arrive. It may already have received this message. Check its page; nothing will be retried automatically."
    internal fun imagePreparationStopped(identity: String?) = identity != null && stoppedUploadIdentity == identity
    internal fun uploadProgress(identity: String): GoogleDirectUploadProtocol.Snapshot? {
        val receipt = directUploadProgress?.takeIf { it.first == identity }?.second
        return if (imagePreparationStopped(identity)) GoogleDirectUploadProtocol.Snapshot(
            GoogleDirectUploadProtocol.Phase.STOPPED, receipt?.fileSupplied == true) else receipt
    }
    internal fun observeUpload(identity: String, receipt: GoogleDirectUploadProtocol.Snapshot) {
        if (directUploadProgress?.first != identity) clearVerificationTextRecovery()
        directUploadProgress = identity to receipt
        if (!imagePreparationStopped(identity) && receipt.phase == GoogleDirectUploadProtocol.Phase.PREPARING && error == imageStoppedMessage)
            error = if (interruptedContext != null || queueHeld) "Your accepted messages are held for review. Your draft is kept." else null
    }
    /** A visible result confirms this crop, even if an optional initial Send lost its callback. */
    internal fun confirmDirectImageResult(identity: String, value: GoogleAiPage.Observation) {
        val receipt = directUploadProgress?.takeIf { it.first == identity }?.second ?: return
        if (!receipt.fileSupplied || imagePreparationStopped(identity) || value.state != "ready" ||
            !value.complete || value.response <= 0L || value.answer.isBlank()) return
        observeUpload(identity, GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.RESULT_READY, true))
        if (unsettledInitial?.delivery == Delivery.UNKNOWN && error == sendAcknowledgementWarning &&
            interruptedContext == null && switchHold == null) {
            unsettledInitial = null
            error = null
        }
    }
    internal var actionDiagnostic: GoogleWebsiteActionDiagnostic? = null
        private set
    internal enum class Delivery { ACCEPTED, FILLING, FILLED, SUBMITTING, UNKNOWN }
    internal data class Pending(val id: Long, val text: String, val display: String, val history: List<LumoMessage>,
        val followup: Boolean, val retainedDraft: String = "", var document: Double? = null, var waitForAnswerChange: Boolean = false,
        val intentId: String = java.util.UUID.randomUUID().toString(), val parts: List<QueuedChatMessage> = emptyList(),
        val createdAt: Long = ChatMessageTime.now(), val photoIntent: GoogleAiPhotoIntent.Request? = null,
        val websiteTurn: Boolean = false) {
        var delivery by mutableStateOf(Delivery.ACCEPTED)
        var attemptId: Long = 0L
        var attemptWasSubmission: Boolean = false
        var sendReadySince: Long? = null
    }
    internal class SwitchHold internal constructor(internal val owner: GoogleAiSearchState, internal val epoch: Long, internal val policy: String?) {
        internal var payload: ScreenChatIntentPayload? = null
        internal var finished = false
    }
    internal val messages = mutableStateListOf<LumoMessage>()
    internal var pending by mutableStateOf<Pending?>(null)
        private set
    internal var revision by mutableLongStateOf(0L)
        private set
    var draft by mutableStateOf("")
    var draftNotice by mutableStateOf<String?>(null); private set
    internal fun editDraft(value: String) {
        if (!composerEnabled) return
        if (value.length > ChatQueue.MAX_CHARACTERS) {
            draftNotice = "That edit exceeds 16,000 characters. Your previous draft is unchanged."
            return
        }
        draftNotice = null
        draft = value
    }
    var streaming by mutableStateOf("")
        internal set
    var error by mutableStateOf<String?>(null)
        internal set
    var hasFollowup by mutableStateOf(false)
        private set
    private var sequence = 0L
    internal var sentMessageRevision by mutableIntStateOf(0); private set
    internal var lastAnswer = ""
    private var replyIdentity = ChatMessageIdentity(createdAt = 0L)
    private val imageFence = GoogleAiImageFence()
    private data class AnswerKey(val request: Long, val document: Double, val response: Long, val answer: String)
    private var returnedAnswerKey: AnswerKey? = null
    private var returnedMessageId: String? = null
    private var settledVisualSubject: Pair<AnswerKey, String>? = null
    private var visualDescriptionRequest = 0L
    internal var imageWork by mutableStateOf<GoogleAiReturnedImages.Work?>(null); private set
    internal val returnedImages = mutableStateMapOf<String, GoogleAiReturnedImages.Batch>()
    internal val returnedImageCandidates = mutableStateMapOf<String, List<GoogleAiReturnedImages.Candidate>>()
    internal val returnedImageStatus = mutableStateMapOf<String, String>()
    private val photoFence = GoogleAiPhotoFallback()
    internal var photoWork by mutableStateOf<GoogleAiPhotoFallback.Work?>(null); private set
    internal val googlePhotoCards = mutableStateMapOf<String, LumoAttachment>()
    internal val googlePhotoStatus = mutableStateMapOf<String, String>()
    private var unavailableImageWork: GoogleAiReturnedImages.Work? = null
    private var photoResolutionRequest = false
    private var photoRequestActive = false
    private var photoClarificationPending = false
    private val websiteConsumedImages = mutableSetOf<String>()
    val streamingCreatedAt: Long get() = replyIdentity.createdAt
    internal var interruptedContext by mutableStateOf<Pending?>(null)
        private set
    private var firstPromptQueued = false
    private var deferredContext: Pending? = null
    private var unsettledInitial: Pending? = null
    private var switchHold by mutableStateOf<SwitchHold?>(null)
    private var parked by mutableStateOf(false)
    private var continuedSeedId: String? = null
    val queuedMessages = mutableStateListOf<QueuedChatMessage>()
    var queueHeld by mutableStateOf(false); private set
    var awaitingAnswer by mutableStateOf(false); private set
    var responding by mutableStateOf(false); internal set
    private var dispatchPolicy: String? = null
    private var queuePolicy: String? = null
    private var dispatchPermitted = true
    private var automaticPermitted = true
    private var awaitingSince: Long? = null
    private data class TimedOutReply(val epoch: Long, val request: Long)
    private var timedOutReply: TimedOutReply? = null
    private companion object {
        const val RESPONSE_DEADLINE_MESSAGE = "Google's next answer could not be identified within 45 seconds. Check its page before explicitly sending any held messages. Nothing was replayed."
    }
    /** The capture host grants only its exact on-device-description route, never a photo owner.
     * Retained originals fail closed; provider-returned pictures are output, not an upload grant. */
    internal fun permitsLocalDescriptionDispatch(epoch: Long, authorized: Boolean, hostOnly: Boolean,
        hasDirectUpload: Boolean, hasAutomaticFileChoice: Boolean, sessionActive: Boolean, ghost: Boolean): Boolean =
        revision == epoch && authorized && !hostOnly && !hasDirectUpload && !hasAutomaticFileChoice && sessionActive && !ghost &&
            (messages.asSequence() + listOfNotNull(pending, deferredContext, interruptedContext, unsettledInitial)
                .asSequence().flatMap { it.history.asSequence() })
                .none { it.role == "user" && it.attachments.isNotEmpty() }
    internal fun updateDispatchPolicy(value: String, permitted: Boolean, automatic: Boolean) {
        val changed = dispatchPolicy != null && dispatchPolicy != value
        if (changed || !permitted || !automatic) clearVerificationTextRecovery()
        dispatchPolicy = value; dispatchPermitted = permitted; automaticPermitted = automatic
        if ((changed || !permitted) && hasExplicitFollowupIntent) {
            holdQueue("Privacy or agent settings changed. Your accepted messages are held for review.")
            cancelPending()
        }
    }
    val hasExplicitFollowupIntent: Boolean get() = hasFollowup || queuedMessages.isNotEmpty() || pending?.followup == true || deferredContext?.followup == true || interruptedContext?.followup == true
    val composerEnabled: Boolean get() = switchHold == null && !parked && interruptedContext == null && unsettledInitial == null
    fun holdForSwitch(): SwitchHold = switchHold ?: SwitchHold(this, revision, dispatchPolicy).also { providerObservation.cancel(revision); stopImageWork(resumable = true); switchHold = it }
    fun switchBlockedReason(hold: SwitchHold): String? = when {
        hold.owner !== this || switchHold !== hold || hold.finished || hold.epoch != revision -> "The Google chat changed. Your accepted message is kept."
        hold.policy != dispatchPolicy -> "Privacy or agent settings changed. Cancel this choice and review the accepted messages again."
        listOfNotNull(pending, deferredContext, interruptedContext, unsettledInitial).any { it.delivery in setOf(Delivery.SUBMITTING, Delivery.UNKNOWN) } ->
            "Google may already have received this message. Wait for its result or check Google's page before changing agents. Nothing was transferred."
        else -> null
    }
    private fun logicalHistory(): List<LumoMessage> {
        val accepted = deferredContext ?: pending?.takeIf { it.followup } ?: interruptedContext
        val acceptedHistory = accepted?.history?.filterNot { it.id == continuedSeedId }.orEmpty()
        val base = if (acceptedHistory.isNotEmpty()) acceptedHistory.dropLast(1) else contextMessages()
        val parts = when {
            accepted == null -> emptyList()
            accepted.parts.isNotEmpty() -> accepted.parts
            else -> listOf(QueuedChatMessage(accepted.intentId, acceptedHistory.lastOrNull()?.text ?: accepted.display, accepted.createdAt))
        }
        val exact = parts + queuedMessages.filterNot { queued -> parts.any { it.id == queued.id } }
        return if (exact.isEmpty()) base else ScreenChatContinuation.withQueued(base, exact)
    }
    private fun logicalDraft(): String = draft
    fun previewForSwitch(hold: SwitchHold): ScreenChatIntentPayload {
        switchBlockedReason(hold)?.let { throw java.io.IOException(it) }
        return ScreenChatIntentPayload(ScreenChatContinuation.prepare(logicalHistory()), logicalDraft())
    }
    fun snapshotForSwitch(hold: SwitchHold): ScreenChatIntentPayload {
        switchBlockedReason(hold)?.let { throw java.io.IOException(it) }
        return ScreenChatIntentPayload(ScreenChatContinuation.prepare(logicalHistory()), logicalDraft()).also { hold.payload = it }
    }
    fun finishSwitch(hold: SwitchHold, payload: ScreenChatIntentPayload): Boolean {
        if (switchBlockedReason(hold) != null || hold.payload !== payload || payload.draft != logicalDraft() ||
            payload.preparedHistory() != runCatching { ScreenChatContinuation.prepare(logicalHistory()) }.getOrNull()) return false
        val retained = logicalDraft()
        stopImageWork(resumable = false)
        if (pending?.followup == true) pending = null
        deferredContext = null; interruptedContext = null; queuedMessages.clear(); queueHeld = false
        draft = retained
        switchHold = null; hold.finished = true; parked = false
        return true
    }
    fun releaseSwitch(hold: SwitchHold, resume: Boolean) {
        if (switchHold !== hold || hold.finished) return
        switchHold = null; hold.finished = true
        if (!resume || hold.policy != dispatchPolicy) { cancelPending(); parked = interruptedContext != null || queuedMessages.isNotEmpty() }
        // An uncertain click is observed, never automatically tried again.
    }
    fun canAcceptContinuation(history: List<LumoMessage>): String? = try {
        GoogleAiPage.continuation(ScreenChatContinuation.prepare(history)); null
    } catch (failure: java.io.IOException) { failure.message ?: "This conversation cannot be transferred unchanged to Google." }
    fun canReplaceForSwitch(): String? = if (queuedMessages.isNotEmpty() || pending?.followup == true || deferredContext != null || interruptedContext != null || unsettledInitial != null ||
        pending?.delivery in setOf(Delivery.SUBMITTING, Delivery.UNKNOWN)) "Google has an accepted request. Return to Google and finish or review it before replacing this chat." else null
    fun contextMessages(): List<LumoMessage> = messages.filterNot { it.id == continuedSeedId }.map {
        LumoMessage(it.role, it.text, displayText = it.displayText, id = it.id, queuedParts = it.queuedParts, createdAt = it.createdAt, replySource = it.replySource)
    }
    /** Called only after the user's Continue gesture and after this new Google owner is adopted. */
    fun continueWith(history: List<LumoMessage>, retainedDraft: String = "", acceptIntent: (() -> Boolean)? = null): Boolean {
        if (switchHold != null || interruptedContext != null || unsettledInitial != null || queuedMessages.isNotEmpty() || pending?.followup == true || deferredContext != null) return false
        val prepared = try { ScreenChatContinuation.prepare(history) }
        catch (failure: java.io.IOException) { error = failure.message; return false }
        val wire = try { GoogleAiPage.continuation(prepared) }
        catch (failure: java.io.IOException) { error = failure.message; return false }
        val latest = prepared.lastOrNull { it.role == "user" } ?: return false
        if (retainedDraft.length > 16_000) { error = "The unsent draft is too long. Nothing was transferred."; return false }
        if (acceptIntent?.invoke() == false) { error = "The source chat changed. Nothing was transferred."; return false }
        val accepted = queue(wire, latest.text, GoogleAiPage.context(prepared), true, deferAfterInitial = true, retainedDraft = retainedDraft,
            intentId = latest.id, parts = latest.queuedParts, createdAt = latest.createdAt)
        if (accepted) {
            continuedSeedId = prepared.firstOrNull { it.role == "user" }?.takeIf {
                it.selectedTextReference || it.attachments.any { file -> file.images.isNotEmpty() } && it.displayText == null
            }?.id
            draft = retainedDraft; interruptedContext = null; parked = false
        }
        return accepted
    }
    fun reset(): Boolean {
        if (hasExplicitFollowupIntent && canReplaceForSwitch() != null) { error = "An accepted Google request is kept. Finish or review it before starting another chat."; return false }
        providerObservation.cancel(revision)
        imageFence.reset(); imageWork = null; returnedAnswerKey = null; returnedMessageId = null; settledVisualSubject = null; visualDescriptionRequest = 0L
        photoFence.cancel(); photoWork = null; photoResolutionRequest = false; unavailableImageWork = null
        photoRequestActive = false; photoClarificationPending = false
        websiteConsumedImages.clear()
        googlePhotoCards.clear(); googlePhotoStatus.clear()
        // Published previews may still be held by a Compose render frame. Drop ownership,
        // rather than recycling a bitmap still being drawn by that last consumer.
        returnedImages.clear(); returnedImageCandidates.clear(); returnedImageStatus.clear()
        revision++; sequence++; pending = null; deferredContext = null; interruptedContext = null; unsettledInitial = null; messages.clear(); draft = ""; streaming = ""; error = null
        queuedMessages.clear(); queueHeld = false; awaitingAnswer = false; awaitingSince = null; responding = false; timedOutReply = null
        replyIdentity = ChatMessageIdentity(createdAt = 0L)
        draftNotice = null
        sentMessageRevision = 0
        hasFollowup = false; lastAnswer = ""; firstPromptQueued = false; switchHold = null; parked = false; continuedSeedId = null
        websiteProgress = WebsiteProgress.HOST_NOT_MOUNTED
        directUploadProgress = null
        websiteReviewStarted = null; websiteReviewPaused = false; providerEventsActive = true
        stoppedUploadIdentity = null
        clearVerificationTextRecovery()
        actionDiagnostic = null
        return true
    }
    /** A successor retains the unsent editor; capture initialization stays host-owned. */
    internal fun newChatOwner(): GoogleAiSearchState? {
        val blocked = when {
            switchHold != null || parked -> "Finish the current agent choice before starting a new Google chat."
            pending != null || awaitingAnswer || responding || streaming.isNotBlank() ->
                "Finish or review Google's accepted messages before starting a new chat."
            else -> canReplaceForSwitch()
        }
        if (blocked != null) { error = blocked; return null }
        return GoogleAiSearchState(requestPolicy).also { it.draft = draft }
    }
    internal fun initialPrompt(value: String?, imageStopped: Boolean = false) {
        if (imageStopped) return
        if (firstPromptQueued || value.isNullOrBlank() || hasFollowup || pending != null || deferredContext != null || interruptedContext != null) return
        firstPromptQueued = true
        if (value.length > 8192) {
            error = "Your screen-search prompt is longer than Google's 8,192-character composer limit. Shorten it in prompt settings or continue in Google's page."
            return
        }
        queue(value, "", emptyList(), false)
    }
    internal fun send(): Boolean {
        if (!composerEnabled) return false
        val original = draft
        val value = normalizedMessage(original.trim()).takeIf { it.isNotBlank() } ?: return false
        val accepted = if (pending != null || awaitingAnswer || responding || queuedMessages.isNotEmpty()) queueMessage(value)
            else queue(value, value, emptyList(), true)
        if (accepted && draft == original) {
            draft = ""
            draftNotice = null
        }
        return accepted
    }
    private fun normalizedMessage(text: String) = if ('\r' in text)
        text.replace("\r\n", "\n").replace('\r', '\n') else text

    internal fun queueMessage(value: String): Boolean {
        if (!composerEnabled || value.isBlank()) return false
        val normalized = normalizedMessage(value)
        if (normalized.any { it.isISOControl() && it !in "\n\t" }) {
            error = "Remove unsupported control characters before sending. Your draft is kept."
            return false
        }
        val proposed = queuedMessages.toList() + QueuedChatMessage(text = normalized)
        val text = ChatQueue.joined(proposed)
        if (text == null || text.length > 8192 || !ChatQueue.withinCharacters(proposed, if (normalizedMessage(draft.trim()) == normalized) "" else draft)) {
            error = "Google can queue up to 8 messages and 8,192 characters. Shorten this draft; nothing was queued."; return false
        }
        if (queuedMessages.isEmpty()) queuePolicy = dispatchPolicy
        queuedMessages.add(proposed.last())
        if (!automaticPermitted || !dispatchPermitted) queueHeld = true
        if (!queueHeld) error = null
        return true
    }
    // Only text still owned exclusively by Ripple can move back to the editor.
    // A queued turn in the browser may already have been submitted without a receipt.
    internal val canRecallQueue: Boolean get() =
        queuedMessages.isNotEmpty() && switchHold == null && interruptedContext == null &&
            deferredContext == null && unsettledInitial == null && pending?.parts.isNullOrEmpty() &&
            (!parked || queueHeld)

    internal fun recallQueue(expected: List<QueuedChatMessage>): Boolean {
        if (!canRecallQueue || queuedMessages.toList() != expected) return false
        if (draft.isNotEmpty()) {
            draftNotice = "Your draft is unchanged. Clear the editor to move the queue here."
            return false
        }
        val text = ChatQueue.joined(expected) ?: return false
        draft = text
        draftNotice = null
        queuedMessages.clear()
        queuePolicy = null
        queueHeld = false
        parked = false
        return true
    }

    internal fun holdQueue(reason: String) { if (queuedMessages.isNotEmpty()) { queueHeld = true; error = reason } }
    internal fun dispatchQueued(automatic: Boolean = true): Boolean {
        if (switchHold != null || parked || pending != null || interruptedContext != null || unsettledInitial != null || awaitingAnswer || responding ||
            queuedMessages.isEmpty() || !dispatchPermitted) return false
        if (automatic && (queueHeld || !automaticPermitted || queuePolicy != dispatchPolicy)) {
            queueHeld = true
            return false
        }
        val parts = queuedMessages.toList()
        val text = ChatQueue.joined(parts) ?: return false
        if (text.length > 8192) { holdQueue("The complete queued turn exceeds Google's limit. Nothing was sent."); return false }
        val accepted = queue(text, text, emptyList(), true, intentId = parts.last().id, parts = parts)
        if (accepted) { queueHeld = false; queuePolicy = dispatchPolicy }
        else holdQueue(error ?: "Review the queued text before sending.")
        return accepted
    }
    private fun queue(text: String, display: String, history: List<LumoMessage>, followup: Boolean, deferAfterInitial: Boolean = false, retainedDraft: String = "",
        intentId: String = java.util.UUID.randomUUID().toString(), parts: List<QueuedChatMessage> = emptyList(),
        createdAt: Long = parts.lastOrNull()?.createdAt ?: ChatMessageTime.now(),
        websiteTurn: Boolean = false, websitePhotoIntent: GoogleAiPhotoIntent.Request? = null): Boolean {
        if (text.length !in 1..8192 || text.any { it.isISOControl() && it !in "\n\t" }) {
            error = "Google accepts up to 8,192 characters without control characters. Your draft is kept."
            return false
        }
        val photoIntent = websitePhotoIntent ?: if (followup && history.isEmpty() && parts.size <= 1 && text == display)
            GoogleAiPhotoIntent.prepare(display, photoClarification = photoClarificationPending) else null
        val wire = if (websiteTurn) text else photoIntent?.wireText ?: text
        if (wire.length > 8192) { error = "The complete photo request exceeds Google's limit. Shorten this draft; nothing was sent."; return false }
        if (pending != null) {
            if (!deferAfterInitial || pending!!.followup || deferredContext != null) return false
            deferredContext = Pending(++sequence, wire, display, history, followup, retainedDraft, intentId = intentId, parts = parts, createdAt = createdAt, photoIntent = photoIntent, websiteTurn = websiteTurn); return true
        }
        photoWork?.let(::finishGooglePhotoWork)
        error = null; pending = Pending(++sequence, wire, display, history, followup, retainedDraft, intentId = intentId, parts = parts, createdAt = createdAt, photoIntent = photoIntent, websiteTurn = websiteTurn); return true
    }
    internal fun current(value: Pending, epoch: Long) = revision == epoch && pending === value
    internal fun ownsReceipt(value: Pending, epoch: Long) = revision == epoch && (pending === value || interruptedContext === value || unsettledInitial === value)
    internal fun mayDispatch(value: Pending, epoch: Long) = current(value, epoch) && dispatchPermitted && !websiteReviewPaused && providerMayRequest() && switchHold == null && !parked && unsettledInitial == null &&
        value.delivery !in setOf(Delivery.SUBMITTING, Delivery.UNKNOWN, Delivery.FILLING)
    internal fun websiteReadyProgress(value: GoogleAiPage.Observation, epoch: Long): WebsiteProgress {
        val accepted = pending
        return when {
            !providerMayRequest() -> WebsiteProgress.PROVIDER_WAIT
            websiteReviewPaused -> WebsiteProgress.MANUAL_REVIEW
            !value.complete -> WebsiteProgress.ANSWER_GENERATING
            awaitingAnswer -> WebsiteProgress.AWAITING_REPLY
            accepted == null -> WebsiteProgress.INTENT_MISSING
            !mayDispatch(accepted, epoch) -> WebsiteProgress.DISPATCH_HELD
            accepted.waitForAnswerChange && !completedResponse(value) -> WebsiteProgress.PRIOR_ANSWER
            accepted.document == null -> WebsiteProgress.READY_TO_FILL
            else -> WebsiteProgress.READY_TO_SEND
        }
    }
    internal fun beginDomAttempt(value: Pending, epoch: Long, submission: Boolean,
        now: Long = System.nanoTime() / 1_000_000L, visible: Boolean = false, hostOnly: Boolean = false, preloadAllowed: Boolean = false): Long? {
        if (!mayDispatch(value, epoch) || submission && !claimProviderRequest()) return null
        providerObservation.begin(value, epoch, visible, hostOnly, preloadAllowed)
        actionDiagnostic = null
        value.attemptId++
        value.attemptWasSubmission = submission
        if (submission && value.sendReadySince == null) value.sendReadySince = now
        value.delivery = if (submission) Delivery.SUBMITTING else Delivery.FILLING
        return value.attemptId
    }
    internal fun interruptDomAttempt(value: Pending, epoch: Long, attemptId: Long) {
        if (!ownsReceipt(value, epoch) || value.attemptId != attemptId ||
            value.delivery !in setOf(Delivery.FILLING, Delivery.SUBMITTING)) return
        value.delivery = if (value.attemptWasSubmission) Delivery.UNKNOWN else Delivery.ACCEPTED
        val detail = if (value.delivery == Delivery.UNKNOWN)
            sendAcknowledgementWarning
        else "Google's composer acknowledgement did not arrive. Your accepted message is held for review."
        error = detail; holdQueue(detail); cancelPending()
    }
    internal fun observationInterrupted(epoch: Long = revision, failure: Throwable = java.io.IOException("Google reader unavailable")) {
        if (revision != epoch) return
        providerObservation.fail(epoch, failure)
        val detail = "Google's page did not respond. Open it to check the conversation; accepted messages are held for review."
        error = detail; holdQueue(detail); cancelPending()
    }
    internal fun checkResponseDeadline(now: Long = System.nanoTime() / 1_000_000L) {
        val since = awaitingSince ?: return
        if (websiteReviewPaused || !awaitingAnswer || now - since < 45_000L) return
        providerObservation.fail(revision, java.net.SocketTimeoutException("Google response timed out"))
        val detail = RESPONSE_DEADLINE_MESSAGE
        timedOutReply = TimedOutReply(revision, imageFence.request)
        awaitingAnswer = false; awaitingSince = null
        error = detail; holdQueue(detail); cancelPending()
    }
    internal fun domResult(value: Pending, epoch: Long, document: Double, raw: String, attemptId: Long,
        now: Long = System.nanoTime() / 1_000_000L): Boolean {
        if (!ownsReceipt(value, epoch) || value.attemptId != attemptId) return false
        val stage = if (value.attemptWasSubmission) GoogleWebsiteActionDiagnostic.Stage.SEND else GoogleWebsiteActionDiagnostic.Stage.FILL
        val receipt = GoogleWebsiteActionReceipt.observe(raw, document, stage)
        actionDiagnostic = receipt.diagnostic
        val detail = receipt.diagnostic?.let { " (${it.detail})" }.orEmpty()
        when (receipt.state) {
            "filled" -> { value.document = document; value.delivery = Delivery.FILLED }
            "sent" -> { sent(value, epoch); return true }
            "waiting" -> {
                // This exact guard receipt proves that the script returned before
                // click(). Never infer retryability from an exception or silence.
                value.delivery = Delivery.FILLED
                if (current(value, epoch)) {
                    websiteProgress = WebsiteProgress.WAITING_FOR_SEND
                    if (now - (value.sendReadySince ?: now) >= 15_000L)
                        failed(value, epoch, "Google's Send button did not become ready within 15 seconds. Nothing was sent; your accepted message is kept for review." + detail)
                }
            }
            "failed" -> {
                value.delivery = Delivery.ACCEPTED
                if (unsettledInitial === value) unsettledInitial = null
                failed(value, epoch, "Google did not click Send. Your accepted message is kept for review." + detail)
            }
            else -> {
                value.delivery = if (value.attemptWasSubmission) Delivery.UNKNOWN else Delivery.ACCEPTED
                error = (if (value.delivery == Delivery.UNKNOWN) "Google may already have received this message. Check its page; it will not be sent again automatically."
                    else "Google's composer could not be verified. Your accepted message is kept.") + detail
                providerObservation.fail(epoch, java.io.IOException(error), value)
                cancelPending()
            }
        }
        return false
    }
    internal fun actionException(value: Pending, epoch: Long, attemptId: Long, failure: Exception) {
        if (revision != epoch || value.attemptId != attemptId) return
        val ownsAttempt = ownsReceipt(value, epoch)
        val acknowledgedReply = awaitingAnswer && websiteAcknowledged(value.intentId)
        if (!ownsAttempt && !acknowledgedReply) return
        providerObservation.fail(epoch, failure, value)
        val stage = if (value.attemptWasSubmission) GoogleWebsiteActionDiagnostic.Stage.SEND else GoogleWebsiteActionDiagnostic.Stage.FILL
        actionDiagnostic = GoogleWebsiteActionDiagnostic.native(stage, failure)
        if (ownsAttempt) interruptDomAttempt(value, epoch, attemptId)
        // A callback can fail after its valid Send receipt settled. Diagnose that
        // exact active reply without recreating a pending or retryable message.
        error = (error ?: "Google's action callback could not finish. Nothing was retried.") +
            " (${requireNotNull(actionDiagnostic).detail})"
    }
    internal fun sent(value: Pending, epoch: Long, now: Long = System.nanoTime() / 1_000_000L) {
        if (!ownsReceipt(value, epoch)) return
        val imageRequestOwned = pending === value && switchHold == null && !parked && dispatchPermitted
        // The immediately preceding settled Google description in this capture owner only.
        // Never inspect transferred history, OCR, another agent, or an older response row.
        val priorVisualSubject = settledVisualSubject?.takeIf { (key, _) ->
            imageRequestOwned && value.history.isEmpty() && key == returnedAnswerKey && key.request > 0 &&
                messages.any { it.id == returnedMessageId && it.role == "assistant" && it.text == key.answer &&
                    it.replySource == ReplySource.provider(ChatProvider.GOOGLE) }
        }?.second
        stopImageWork(resumable = true)
        if (imageRequestOwned) {
            imageFence.sent()
            visualDescriptionRequest = imageFence.request
            providerObservation.sent(value, epoch, imageFence.request)
        } else { imageFence.cancel(); providerObservation.cancel(epoch) }
        // Selection setup, transferred conversations and combined queue turns cannot supply a lookup.
        val photoIntent = if (imageRequestOwned && value.followup && (value.history.isEmpty() || value.websiteTurn) && value.parts.size <= 1)
            value.photoIntent else null
        photoResolutionRequest = photoIntent?.resolveFromReply == true
        photoRequestActive = photoIntent != null
        photoFence.sent(imageFence.request, photoIntent?.query, photoResolutionRequest, priorVisualSubject)
        imageWork = null; returnedAnswerKey = null; returnedMessageId = null
        if (pending === value) { pending = deferredContext?.also { it.waitForAnswerChange = true }; deferredContext = null }
        if (interruptedContext === value) interruptedContext = null
        if (unsettledInitial === value) unsettledInitial = null
        streaming = ""; awaitingAnswer = true; awaitingSince = now; timedOutReply = null
        replyIdentity = ChatMessageIdentity()
        if (value.history.isNotEmpty()) {
            messages.clear(); messages.addAll(value.history)
            // A Continue replacement can remove earlier Google response rows. Only
            // their unreachable image references retire; published pixels are not recycled.
            val retainedIds = messages.mapTo(HashSet()) { it.id }
            returnedImages.keys.toList().filterNot { it in retainedIds }.forEach { returnedImages.remove(it) }
            returnedImageCandidates.keys.toList().filterNot { it in retainedIds }.forEach { returnedImageCandidates.remove(it) }
            returnedImageStatus.keys.toList().filterNot { it in retainedIds }.forEach { returnedImageStatus.remove(it) }
            googlePhotoCards.keys.toList().filterNot { it in retainedIds }.forEach { googlePhotoCards.remove(it) }
            googlePhotoStatus.keys.toList().filterNot { it in retainedIds }.forEach { googlePhotoStatus.remove(it) }
        }
        else if (value.display.isNotBlank() && messages.none { it.id == value.intentId }) messages += LumoMessage("user", value.display,
            displayText = value.display, id = value.intentId, queuedParts = value.parts, createdAt = value.createdAt)
        if (value.parts.isNotEmpty()) queuedMessages.removeAll { part -> value.parts.any { it.id == part.id } }
        if (interruptedContext == null && queuedMessages.isEmpty()) parked = false
        if (value.followup) { hasFollowup = true; sentMessageRevision++ }
    }
    internal fun failed(value: Pending, epoch: Long, detail: String) {
        if (ownsReceipt(value, epoch)) {
            providerObservation.fail(epoch, java.io.IOException(detail), value)
            error = detail; holdQueue(detail); cancelPending()
        }
    }
    internal fun providerObservationFailed(epoch: Long, failure: Throwable, owner: Pending? = null) {
        if (revision == epoch) providerObservation.fail(epoch, failure, owner)
    }
    /** The hidden browser's own failure must remain visible in the native capture chat too. */
    internal fun browserUnavailable(epoch: Long): Boolean {
        if (revision != epoch) return false
        val detail = GoogleWebsitePageFailure.BROWSER_UNAVAILABLE.message
        providerObservation.fail(epoch, java.io.IOException(detail))
        error = detail; holdQueue(detail); cancelPending(epoch, suspendImages = true)
        return true
    }
    internal fun cancelPending(epoch: Long = revision, suspendImages: Boolean = false) {
        if (revision != epoch) return
        providerObservation.cancel(epoch)
        stopImageWork(resumable = suspendImages)
        pending?.takeIf { !it.followup && it.delivery in setOf(Delivery.SUBMITTING, Delivery.UNKNOWN) }?.let {
            it.delivery = Delivery.UNKNOWN; unsettledInitial = it
        }
        (deferredContext ?: pending)?.takeIf { it.followup }?.let {
            if (it.delivery == Delivery.SUBMITTING) it.delivery = Delivery.UNKNOWN
            if (it.delivery == Delivery.FILLING) it.delivery = Delivery.ACCEPTED
            interruptedContext = it; parked = true
        }
        if (queuedMessages.isNotEmpty()) { queueHeld = true; parked = true }
        sequence++; pending = null; deferredContext = null
    }
    internal fun stopImagePreparation(identity: String, epoch: Long = revision): Boolean {
        if (revision != epoch || uploadProgress(identity)?.canStop == false) return false
        clearVerificationTextRecovery()
        stoppedUploadIdentity = identity
        holdImageIntent(epoch)
        return true
    }
    internal fun verificationPage(url: String?, inlineUrl: String?): Boolean =
        GoogleWebsitePagePolicy.unsupportedPage(url) == GoogleWebsitePageFailure.VERIFICATION ||
            (inlineUrl != null && inlineUrl == url && GoogleAiPage.googlePage(url))

    internal fun pauseForVerification(pageUrl: String?, identity: String?, epoch: Long = revision,
        photoOwner: VerificationPhotoOwner? = null, inlineUrl: String? = null): Boolean {
        if (revision != epoch || error != GoogleWebsitePageFailure.VERIFICATION.message ||
            !verificationPage(pageUrl, inlineUrl)) return false
        val wasVerificationPause = verificationPause == photoOwner && photoOwner != null
        val mayRecover = identity != null && (!imagePreparationStopped(identity) || wasVerificationPause) &&
            photoOwner != null && photoOwner.identity == identity && photoOwner.epoch == revision &&
            photoOwner.captureRevision >= 0 && photoOwner.browserSession.isNotBlank() &&
            directUploadProgress?.first == identity
        clearVerificationTextRecovery()
        if (mayRecover) { verificationPause = photoOwner; verificationPriorAnswer = returnedAnswerKey }
        if (identity != null) stoppedUploadIdentity = identity
        cancelPending(epoch, suspendImages = true)
        return true
    }
    private fun clearVerificationTextRecovery() {
        verificationPause = null; verificationReturn = null; verificationPriorAnswer = null; verificationTextOwner = null
        verificationTextAfterSequence = Long.MAX_VALUE
    }
    /** The existing Back-to-chat button requests observation, never an upload or a Send. */
    internal fun returnedFromVerification(owner: VerificationPhotoOwner): Boolean {
        if (owner.epoch != revision || verificationPause != owner || !imagePreparationStopped(owner.identity) ||
            directUploadProgress?.first != owner.identity) return false
        verificationReturn = owner
        return true
    }
    internal fun verificationReturnPending(owner: VerificationPhotoOwner) = owner.epoch == revision &&
        verificationPause == owner && verificationReturn == owner
    internal fun verificationTextReady(owner: VerificationPhotoOwner?) = owner != null && owner.epoch == revision &&
        verificationTextOwner == owner && imagePreparationStopped(owner.identity) &&
        directUploadProgress?.first == owner.identity
    /** Keep the photo stopped; only later explicit text turns may use its already observed page. */
    internal fun resumeVerifiedText(owner: VerificationPhotoOwner, value: GoogleAiPage.Observation, sameDocument: Boolean): Boolean {
        if (!verificationReturnPending(owner) || !sameDocument || !dispatchPermitted || !automaticPermitted || switchHold != null ||
            !imagePreparationStopped(owner.identity) || directUploadProgress?.first != owner.identity ||
            value.state != "ready" || !value.complete || value.attentionReason.isNotEmpty() ||
            !value.document.isFinite() || value.document <= 0 || value.response <= 0 || value.answer.isBlank() ||
            !completedResponse(value) || returnedAnswerKey == verificationPriorAnswer) return false
        verificationTextOwner = owner; verificationTextAfterSequence = sequence
        verificationPause = null; verificationReturn = null
        firstPromptQueued = true // A manual, completed image search must never requeue its initial preprompt.
        return true
    }
    internal fun imageTurnMayDispatch(value: Pending, identity: String?, owner: VerificationPhotoOwner?): Boolean =
        !imagePreparationStopped(identity) || owner?.identity == identity && verificationTextReady(owner) &&
            value.followup && value.id > verificationTextAfterSequence
    internal fun retryImagePreparation(identity: String, epoch: Long = revision): Boolean {
        if (revision != epoch || uploadProgress(identity)?.canRetry != true) return false
        clearVerificationTextRecovery()
        stoppedUploadIdentity = identity
        holdImageIntent(epoch)
        return true
    }
    private fun holdImageIntent(epoch: Long) {
        cancelPending(epoch, suspendImages = true)
        error = if (unsettledInitial?.delivery == Delivery.UNKNOWN || interruptedContext?.delivery == Delivery.UNKNOWN)
            "Google may already have received this message. It is held for review and will not be resent automatically. Your draft is kept."
        else imageStoppedMessage
    }
    internal fun resumeContext(recheckDocument: Boolean = false) {
        val value = interruptedContext ?: return
        if (switchHold != null || unsettledInitial != null || value.delivery in setOf(Delivery.SUBMITTING, Delivery.UNKNOWN)) {
            error = "Google may already have received this message. Check its page before sending anything again."; return
        }
        // A filled textarea is safe to validate again, but a previous click is never replayed.
        if (recheckDocument) value.document = null // Refill only an empty/exact composer on the newly reviewed document.
        value.waitForAnswerChange = false // Explicit review permits a safe unsent turn after an unidentifiable prior answer.
        value.sendReadySince = null
        pending = value; value.delivery = if (value.document == null) Delivery.ACCEPTED else Delivery.FILLED
        interruptedContext = null; parked = false; error = null
    }
    internal fun resumeQueued() {
        if (switchHold != null || interruptedContext != null || unsettledInitial != null || pending != null) return
        parked = false
        if (!dispatchQueued(automatic = false) && (awaitingAnswer || responding))
            holdQueue("Wait for Google's current response, then review and send the queue.")
    }
    private fun imageSnapshot(value: GoogleAiPage.Observation) = GoogleAiImageFence.Snapshot(value.document, value.response, value.markdown, value.imageSet)
    private fun stopImageWork(resumable: Boolean) {
        settledVisualSubject = null; visualDescriptionRequest = 0L
        photoWork?.let { if (googlePhotoCards[it.key.messageId] == null)
            googlePhotoStatus[it.key.messageId] = "Google Images lookup paused." }
        photoFence.cancel(); photoWork = null; photoResolutionRequest = false; unavailableImageWork = null
        photoRequestActive = false; photoClarificationPending = false
        imageWork?.let { work ->
            if (returnedImages[work.messageId]?.attachment?.images.isNullOrEmpty())
                returnedImageStatus[work.messageId] = "Photo previews paused. The source links are kept."
        }
        if (resumable) imageFence.hold() else imageFence.cancel()
        imageWork = null
    }
    /** Only a fresh, same-document ready read may clear this exact obsolete page-gate label. */
    internal fun readerReady(epoch: Long, value: GoogleAiPage.Observation, sameDocument: Boolean) {
        if (revision == epoch && sameDocument && value.state == "ready" && value.complete &&
            value.attentionReason.isEmpty() && value.document.isFinite() && value.document > 0 &&
            dispatchPermitted && switchHold == null && !parked &&
            error == GoogleWebsitePageFailure.VERIFICATION.message) error = null
    }
    internal fun rememberImageBaseline(value: GoogleAiPage.Observation) { imageFence.remember(imageSnapshot(value)) }
    internal fun completedResponse(value: GoogleAiPage.Observation): Boolean = !awaitingAnswer && returnedAnswerKey ==
        AnswerKey(imageFence.request, value.document, value.response, value.markdown)
    internal fun observeAnswer(value: GoogleAiPage.Observation) {
        val snapshot = imageSnapshot(value)
        if (!imageFence.observe(snapshot, value.complete)) return
        if (value.complete && value.answer.isNotBlank()) requestPolicy.recordSuccess()
        val key = AnswerKey(imageFence.request, value.document, value.response, value.markdown)
        // A transient Copy/Stop observation can mark a growing DOM response complete.
        // Its later text still belongs to the same request/document/response row.
        val prior = returnedAnswerKey
        val sameResponse = prior != null && prior.request == key.request &&
            prior.document == key.document && prior.response == key.response
        val existing = if (sameResponse) messages.indexOfFirst { it.id == returnedMessageId } else -1
        if (!value.complete) {
            settledVisualSubject = null
            photoClarificationPending = false
            photoFence.observe(GoogleAiPhotoFallback.Key(revision, imageFence.request, value.document, value.response,
                returnedMessageId.orEmpty(), value.markdown), complete = false, hasPageImages = false, eligible = dispatchPermitted)
            photoWork = null
            if (existing >= 0) { googlePhotoCards.remove(messages[existing].id); googlePhotoStatus.remove(messages[existing].id) }
            if (existing >= 0 && value.markdown.isNotBlank()) {
                messages[existing] = messages[existing].copy(text = value.markdown)
                streaming = ""
                if (imageWork?.messageId == messages[existing].id) imageWork = null
            } else answer(value.markdown, false)
            return
        }
        settledVisualSubject = if (prior == key && key.request > 0 && visualDescriptionRequest == key.request &&
            dispatchPermitted && switchHold == null && !parked && key.document.isFinite() && key.document > 0 && key.response > 0) {
            GoogleAiPhotoSubject.fromCurrentReply(value.answer)?.let { key to it } ?: settledVisualSubject?.takeIf { (owned, _) ->
                // A successfully published public-photo query belongs only to this exact
                // unchanged response row; an unrelated reply cannot inherit it.
                owned == key && returnedMessageId?.let { googlePhotoCards[it]?.images?.isNotEmpty() } == true
            }
        } else null
        val display = value.markdown.ifBlank { if (value.images.isNotEmpty()) GoogleAiReturnedImages.IMAGE_ONLY_CAPTION else "" }
        if (display.isBlank()) return
        if ((returnedAnswerKey != key || existing >= 0 && messages[existing].text != display) &&
            (existing >= 0 || value.markdown != lastAnswer || awaitingAnswer || value.images.isNotEmpty() && messages.isEmpty())) {
            val message = if (existing >= 0) messages[existing].copy(text = display) else {
                if (!ChatMessageTime.known(replyIdentity.createdAt)) replyIdentity = ChatMessageIdentity()
                replyIdentity.assistant(display, replySource = ReplySource.provider(ChatProvider.GOOGLE))
            }
            if (existing >= 0) messages[existing] = message else messages += message
            returnedMessageId = message.id; returnedAnswerKey = key
            if (awaitingAnswer) providerObservation.complete(revision, imageFence.request)
            lastAnswer = value.markdown; streaming = ""; awaitingAnswer = false; awaitingSince = null
            replyIdentity = ChatMessageIdentity(createdAt = 0L)
        }
        // A late complete row can resolve the display warning without reopening a
        // timed-out dispatch. Keep parked/held intents and the recorded failure intact.
        if (timedOutReply == TimedOutReply(revision, key.request) && returnedAnswerKey == key &&
            value.state == "ready" && key.document.isFinite() && key.document > 0 && key.response > 0 &&
            messages.any { it.id == returnedMessageId && it.role == "assistant" && it.text == display }) {
            if (error == RESPONSE_DEADLINE_MESSAGE) error = null
            timedOutReply = null
        }
        if (returnedAnswerKey != key || pending != null || switchHold != null || parked || interruptedContext != null) return
        val message = returnedMessageId ?: return
        if (message in websiteConsumedImages) return
        if (prior != null && prior != key && sameResponse) {
            googlePhotoCards.remove(message); googlePhotoStatus.remove(message)
        }
        val photoKey = GoogleAiPhotoFallback.Key(revision, imageFence.request, value.document, value.response, message, value.markdown)
        val work = imageFence.work(revision, snapshot, message, value.images)
        val currentCandidates = if (work == null) emptyList() else value.images
        val pagePhotosReady = pagePreviewsPresent(message, currentCandidates)
        val pagePhotosPending = pagePreviewsPending(photoKey, currentCandidates)
        photoClarificationPending = photoRequestActive && !pagePhotosReady && googlePhotoCards[message]?.images.isNullOrEmpty() &&
            GoogleAiPhotoIntent.asksPhotoClarification(value.markdown)
        val nextPhotoWork = photoFence.observe(photoKey, complete = true, hasPageImages = pagePhotosReady,
            eligible = dispatchPermitted && !pagePhotosPending)
        if (photoWork !== nextPhotoWork) {
            photoWork = nextPhotoWork
            if (nextPhotoWork != null) googlePhotoStatus[message] = "Looking for photos in Google Images…"
            else if (googlePhotoCards[message] == null) googlePhotoStatus.remove(message)
        }
        if (pagePhotosReady) { googlePhotoCards.remove(message); googlePhotoStatus.remove(message) }
        else if (photoResolutionRequest && !pagePhotosPending && nextPhotoWork == null &&
            googlePhotoCards[message] == null && !photoFence.hasSubject(value.markdown))
            googlePhotoStatus[message] = "Google did not identify a clear photo subject. Name what you want to see."
        if (returnedImageCandidates[message].orEmpty() != value.images) {
            // Published previews may still be drawn elsewhere. Drop only references.
            returnedImages.remove(message); returnedImageCandidates.remove(message); returnedImageStatus.remove(message)
            if (imageWork?.messageId == message) imageWork = null
        }
        if (work == null) return
        returnedImageCandidates[message] = work.candidates
        val published = returnedImages[message]
        // A page may contain a mix of usable and failed thumbnails. Keep the successfully
        // decoded subset while the owning response and its full candidate list are unchanged.
        if (published != null && pagePreviewsPresent(message, work.candidates)) {
            imageWork = null; returnedImageStatus[message] = ""; return
        }
        if (published != null && published.candidates != work.candidates) returnedImages.remove(message)
        if (imageWork !== work) {
            imageWork?.let { previous -> returnedImageStatus[previous.messageId] = "Photo previews paused. The source links are kept." }
            imageWork = work; returnedImageStatus[message] = "Loading Google photos…"
        }
    }
    internal fun ownsGooglePhotos(work: GoogleAiPhotoFallback.Work): Boolean = photoWork === work && photoFence.owns(work) &&
        revision == work.key.revision && dispatchPermitted && switchHold == null && !parked && pending == null && interruptedContext == null &&
        returnedAnswerKey == AnswerKey(work.key.request, work.key.document, work.key.response, work.key.answer) &&
        returnedMessageId == work.key.messageId && !pagePreviewsPresent(work.key.messageId, returnedImageCandidates[work.key.messageId].orEmpty()) &&
        !pagePreviewsPending(work.key, returnedImageCandidates[work.key.messageId].orEmpty()) &&
        messages.any { it.id == work.key.messageId && it.text == work.key.answer }
    private fun pagePreviewsPresent(message: String, candidates: List<GoogleAiReturnedImages.Candidate>): Boolean =
        candidates.isNotEmpty() && returnedImageCandidates[message] == candidates && returnedImages[message]?.let {
            it.candidates.all { candidate -> candidate in candidates } && it.attachment.images.isNotEmpty()
        } == true
    private fun pagePreviewsPending(key: GoogleAiPhotoFallback.Key, candidates: List<GoogleAiReturnedImages.Candidate>): Boolean {
        if (candidates.isEmpty() || pagePreviewsPresent(key.messageId, candidates)) return false
        if (imageFence.current?.let { it.request == key.request && it.revision == key.revision && it.document == key.document &&
            it.response == key.response && it.messageId == key.messageId && it.answer == key.answer && it.candidates == candidates && imageFence.owns(it) } != true) return false
        if (returnedImageCandidates[key.messageId] == candidates && returnedImages[key.messageId]?.attachment?.images?.isEmpty() == true) return false
        return unavailableImageWork?.let { failed ->
            failed.revision == key.revision && failed.request == key.request && failed.document == key.document &&
                failed.response == key.response && failed.messageId == key.messageId && failed.answer == key.answer &&
                failed.candidates == candidates && imageFence.owns(failed)
        } != true
    }
    internal fun googlePhotosNeeded(work: GoogleAiPhotoFallback.Work, value: GoogleAiPage.Observation): Boolean =
        value.state == "ready" && value.complete && value.document == work.key.document && value.response == work.key.response &&
        value.markdown == work.key.answer && !pagePreviewsPresent(work.key.messageId, value.images) && !pagePreviewsPending(work.key, value.images)
    /** IO permission callback reads only synchronized request ownership, never Compose or a WebView. */
    internal fun googlePhotoFetchCurrent(work: GoogleAiPhotoFallback.Work): Boolean = photoFence.owns(work)
    internal fun publishGooglePhotos(work: GoogleAiPhotoFallback.Work, attachment: LumoAttachment): Boolean {
        if (!ownsGooglePhotos(work)) return false
        googlePhotoCards[work.key.messageId] = attachment
        if (attachment.images.isNotEmpty()) GoogleAiPhotoSubject.safe(work.query)?.let { query ->
            // ownsGooglePhotos has already authenticated request, document, response,
            // message and exact answer. Retain no older history or unconfirmed query.
            settledVisualSubject = AnswerKey(work.key.request, work.key.document, work.key.response, work.key.answer) to query
        }
        if (work.contextual) googlePhotoStatus[work.key.messageId] = "Similar public images for: ${work.query}"
        else googlePhotoStatus.remove(work.key.messageId)
        return true
    }
    internal fun googlePhotosUnavailable(work: GoogleAiPhotoFallback.Work) {
        if (ownsGooglePhotos(work)) googlePhotoStatus[work.key.messageId] = "Google Images could not return a photo."
    }
    internal fun finishGooglePhotoWork(work: GoogleAiPhotoFallback.Work) {
        if (photoWork !== work) return
        if (googlePhotoCards[work.key.messageId] == null && googlePhotoStatus[work.key.messageId] == "Looking for photos in Google Images…")
            googlePhotoStatus[work.key.messageId] = "Google Images lookup paused."
        photoFence.cancel(); photoWork = null
    }
    internal fun ownsImages(work: GoogleAiReturnedImages.Work): Boolean = imageWork === work && imageFence.owns(work) &&
        revision == work.revision && switchHold == null && !parked && pending == null && interruptedContext == null &&
        messages.any { it.id == work.messageId && it.text == work.answer.ifBlank { GoogleAiReturnedImages.IMAGE_ONLY_CAPTION } }
    /** Thread-safe callback for the public-image IO transport; never reads a WebView. */
    internal fun imageFetchCurrent(work: GoogleAiReturnedImages.Work): Boolean = imageFence.owns(work)
    internal fun publishImages(work: GoogleAiReturnedImages.Work, batch: GoogleAiReturnedImages.Batch): Boolean {
        if (!ownsImages(work)) return false
        returnedImages[work.messageId] = batch
        unavailableImageWork = if (batch.attachment.images.isEmpty()) work else null
        returnedImageStatus[work.messageId] = if (batch.attachment.images.isEmpty()) "Photo previews unavailable. The source links are kept." else ""
        return true
    }
    internal fun imagesUnavailable(work: GoogleAiReturnedImages.Work) {
        if (ownsImages(work)) {
            unavailableImageWork = work
            returnedImageStatus[work.messageId] = "Photo previews unavailable. The source links are kept."
        }
    }
    internal fun imagesPaused(work: GoogleAiReturnedImages.Work) {
        if (imageWork === work && returnedImages[work.messageId]?.attachment?.images.isNullOrEmpty())
            returnedImageStatus[work.messageId] = "Photo previews paused. The source links are kept."
    }
    internal fun imagesLoading(work: GoogleAiReturnedImages.Work) {
        if (ownsImages(work)) returnedImageStatus[work.messageId] = "Loading Google photos…"
    }
    internal fun answer(text: String, complete: Boolean) {
        if (text.isBlank() || text == lastAnswer) return
        if (!ChatMessageTime.known(replyIdentity.createdAt)) replyIdentity = ChatMessageIdentity()
        streaming = text
        if (complete) {
            messages += replyIdentity.assistant(text, replySource = ReplySource.provider(ChatProvider.GOOGLE))
            if (awaitingAnswer) providerObservation.complete(revision, imageFence.request)
            lastAnswer = text; streaming = ""; awaitingAnswer = false; awaitingSince = null
            replyIdentity = ChatMessageIdentity(createdAt = 0L)
        }
    }

    /** The broker has already validated current-question Send or exact-history authorization. */
    internal fun websiteSubmit(history: List<LumoMessage>, reuse: Boolean): String {
        if (pending != null || awaitingAnswer || responding || switchHold != null || parked || interruptedContext != null)
            throw java.io.IOException("Finish or review Google's current request before starting another.")
        val exact = GoogleWebsiteContract.visible(history)
        val latest = exact.last()
        val display = requireNotNull(latest.displayText)
        val intent = if (latest.queuedParts.size <= 1) GoogleAiPhotoIntent.prepare(display, photoClarificationPending) else null
        val seed = if (reuse || exact.size == 1) display else GoogleWebsiteContract.seed(exact)
        val wire = if (intent?.resolveFromReply == true) seed + intent.wireText.removePrefix(display) else seed
        val accepted = queue(wire, display, if (reuse || exact.size == 1) emptyList() else exact, true,
            intentId = latest.id, parts = latest.queuedParts, createdAt = latest.createdAt,
            websiteTurn = true, websitePhotoIntent = intent)
        if (!accepted) throw java.io.IOException(error ?: "Google's complete request could not be queued. Nothing was sent.")
        return latest.id
    }
    internal fun websiteAcknowledged(intentId: String): Boolean = messages.lastOrNull { it.role == "user" }?.id == intentId &&
        hasFollowup && pending?.intentId != intentId && interruptedContext?.intentId != intentId
    internal fun websitePartial(intentId: String): String? {
        if (!websiteAcknowledged(intentId)) return null
        return streaming.takeIf { it.isNotBlank() } ?: returnedMessageId?.takeIf { returnedAnswerKey?.request == imageFence.request }
            ?.let { id -> messages.lastOrNull { it.id == id && it.role == "assistant" }?.text }
    }
    internal fun websiteSnapshot(intentId: String, value: GoogleAiPage.Observation): GoogleWebsiteSnapshot? {
        if (!websiteAcknowledged(intentId) || !value.complete || !completedResponse(value)) return null
        val id = returnedMessageId ?: return null
        val message = messages.lastOrNull()?.takeIf { it.id == id && it.role == "assistant" } ?: return null
        val loading = photoWork?.key?.messageId == id || imageWork?.let { it.messageId == id && returnedImages[id] == null &&
            returnedImageStatus[id] == "Loading Google photos…" } == true
        val note = if (loading || googlePhotoCards[id]?.images?.isNotEmpty() == true || returnedImages[id]?.attachment?.images?.isNotEmpty() == true) null
            else googlePhotoStatus[id] ?: returnedImageStatus[id]
        return GoogleWebsiteSnapshot(imageFence.request, value.document, value.response, id,
            message.text + if (note.isNullOrBlank()) "" else "\n\nRipple: $note", loading)
    }
    internal fun websiteTakePhotos(messageId: String): List<LumoAttachment> {
        websiteConsumedImages += messageId
        val result = listOfNotNull(returnedImages.remove(messageId)?.attachment, googlePhotoCards.remove(messageId))
        if (imageWork?.messageId == messageId) imageWork = null
        if (photoWork?.key?.messageId == messageId) finishGooglePhotoWork(requireNotNull(photoWork))
        return result.filter { it.images.isNotEmpty() }
    }
    internal fun websiteDiscardPhotos() {
        (returnedImages.values.map { it.attachment } + googlePhotoCards.values).forEach { it.discard() }
        returnedImages.clear(); googlePhotoCards.clear()
    }
}

/** User-facing preparation step shown only while the conversation is empty; derived
 * from the owned progress enum, never from page content, URLs or account data. */
internal fun googleAiPreparationDetail(progress: GoogleAiSearchState.WebsiteProgress): String? = when (progress) {
    GoogleAiSearchState.WebsiteProgress.HOST_NOT_MOUNTED,
    GoogleAiSearchState.WebsiteProgress.VIEW_WAIT,
    GoogleAiSearchState.WebsiteProgress.HOST_INACTIVE -> "Opening the private browser…"
    GoogleAiSearchState.WebsiteProgress.PAGE_LOADING -> "Opening Google…"
    GoogleAiSearchState.WebsiteProgress.UNSUPPORTED_PAGE -> "Checking Google's page…"
    GoogleAiSearchState.WebsiteProgress.READING,
    GoogleAiSearchState.WebsiteProgress.READER_WAITING -> "Reading Google's page…"
    GoogleAiSearchState.WebsiteProgress.ATTENTION -> "Google's page needs attention…"
    GoogleAiSearchState.WebsiteProgress.PROVIDER_WAIT -> "Waiting for Google's server…"
    else -> null
}

/** Native transcript/composer over Google's actual request-owned page; auth/challenges remain interactive. */
@Composable
internal fun GoogleAiSearchChat(
    startUrl: String, visible: Boolean, modifier: Modifier = Modifier,
    state: GoogleAiSearchState,
    onCreated: (WebView) -> Unit, onDisposed: (WebView) -> Unit,
    directUpload: DirectImageUpload? = null,
    selectionPreview: GoogleAiSelectionPreview? = null,
    canSubmitDirectUpload: ((DirectImageUpload) -> Boolean)? = null,
    browserSessionId: String? = null,
    onReturn: (() -> Unit)? = null,
    onImageSearchUnavailable: (() -> Unit)? = null,
    onRetryImageSearch: ((String) -> Unit)? = null,
    initialPrompt: String? = null,
    preloadAllowed: Boolean = false,
    localDescriptionOnly: Boolean = false,
    composerHeader: (@Composable (@Composable () -> Unit) -> Unit)? = null,
    onNewChat: (() -> Unit)? = null,
    onFollowupSubmitted: ((String) -> Unit)? = null,
    onComposerFocusChanged: ((Boolean) -> Unit)? = null,
    submissionEnabled: Boolean = true,
    hostOnly: Boolean = false,
    onWebsiteObservation: ((GoogleAiPage.Observation) -> Unit)? = null,
    keepReadingInBackground: () -> Boolean = { false },
    websiteFileChoice: ((WebView, android.webkit.WebChromeClient.FileChooserParams) -> android.net.Uri?)? = null,
    onWebsiteAutomationReady: ((WebView, (Float, Float) -> Boolean) -> Unit)? = null,
    onWebsiteFailure: ((GoogleWebsitePageFailure) -> Unit)? = null,
    imagePreparationBusy: Boolean = false,
    imagePreparationError: String? = null,
    websiteManual: Boolean = false,
    websiteObservationEnabled: Boolean = true,
    websiteAutomationHeld: Boolean = false,
    onWebsiteReturn: (() -> Unit)? = null,
    onWebsiteReviewObservation: ((GoogleAiPage.Observation, Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val text = Color(ThemeSupport.text(context))
    val outline = Color(ThemeSupport.glassOutline(context))
    val interfaceTheme = LocalInterfaceTheme.current
    val shape = interfaceShape(20.dp)
    val gradient = Brush.linearGradient(listOf(Color(ThemeSupport.glassTop(context)), Color(ThemeSupport.glassBottom(context))))
    val composerMaterial = if (interfaceTheme == ThemeStyle.CLASSIC)
        Modifier.classicGlassDepth(shape, InterfaceProminence.CONTROL).background(gradient, shape).border(1.dp, outline, shape)
        else Modifier.interfaceSurface(shape, InterfaceProminence.CONTROL)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val active = (visible || preloadAllowed) && lifecycleState.isAtLeast(Lifecycle.State.RESUMED) || hostOnly && keepReadingInBackground()
    val previewImage = selectionPreview?.imageFor(state, browserSessionId)
    var view by remember(browserSessionId, state.revision) { mutableStateOf<WebView?>(null) }
    var localManual by remember(browserSessionId, state.revision) { mutableStateOf(false) }
    val manual = if (hostOnly) websiteManual else localManual
    var providerWait by remember(state) { mutableLongStateOf(state.requestPolicy.remainingMillis()) }
    val retainedHostIdle = hostOnly && !websiteObservationEnabled && !websiteAutomationHeld
    LaunchedEffect(state, state.providerWaitRevision, active, retainedHostIdle) {
        if (retainedHostIdle) return@LaunchedEffect
        do {
            providerWait = state.requestPolicy.remainingMillis()
            if (!active) break
            delay(if (providerWait > 0) minOf(providerWait, 1_000L) else 1_000L)
        } while (true)
    }
    val preparationOperation = state.backgroundPreparationOperation
    var ready by remember(browserSessionId, state.revision) { mutableStateOf(false) }
    var inlineVerification by remember(browserSessionId, state.revision, view) { mutableStateOf<String?>(null) }
    val verificationViewToken = remember(browserSessionId, state.revision, view) { Any() }
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val debugStatus by DebugDiagnostics.status.collectAsState()
    val developerDiagnostics = developerOptionsEnabled()
    val countDiagnosticsAllowed by rememberUpdatedState(developerDiagnostics && debugStatus.enabled &&
        !debugStatus.privateBlocked && visible && active && !manual)
    val countView by rememberUpdatedState(view)
    var pageCounts by remember(state, browserSessionId, view, state.revision) { mutableStateOf<GoogleAiPageCounts.Counts?>(null) }
    var countError by remember(state, browserSessionId, view, state.revision) { mutableStateOf<String?>(null) }
    var countOwner by remember(state, browserSessionId, view, state.revision) { mutableStateOf<Any?>(null) }
    var countJob by remember(state, browserSessionId, view, state.revision) { mutableStateOf<Job?>(null) }
    DisposableEffect(state, browserSessionId, view, state.revision) {
        onDispose { countJob?.cancel() }
    }
    LaunchedEffect(countDiagnosticsAllowed) {
        if (!countDiagnosticsAllowed) { countJob?.cancel(); pageCounts = null; countError = null }
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var findInChat by remember(state, state.revision) { mutableStateOf(false) }
    var tailFollowing by remember(state, state.revision) { mutableStateOf(true) }
    var initialScrollDone by rememberSaveable(state, state.revision) { mutableStateOf(false) }
    var composerMenuOpen by remember(state, state.revision) { mutableStateOf(false) }
    var manualScrollGeneration by remember(state, state.revision) { mutableIntStateOf(0) }
    val replyAutoFollow = rememberChatAutoFollowEnabled()
    val sentTurn = remember(scroll, state, state.revision) { ChatScrollMechanics.SentTurn(state.sentMessageRevision) }
    val jumpScroll = remember(scroll, state, state.revision) { object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput) {
                manualScrollGeneration++
                sentTurn.consume(state.sentMessageRevision)
                if (scroll.canScrollBackward && ChatScrollMechanics.isUpward(available.y)) tailFollowing = false
            }
            return Offset.Zero
        }
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (ChatScrollMechanics.isUpward(consumed.y)) tailFollowing = false
            return Offset.Zero
        }
    } }
    LaunchedEffect(scroll, state) {
        var leftBottom = false
        snapshotFlow { scroll.canScrollForward to tailFollowing }.collect { (forward, following) ->
            if (following) leftBottom = false
            else if (forward) leftBottom = true
            else if (leftBottom) { tailFollowing = true; leftBottom = false }
        }
    }
    val currentVisible by rememberUpdatedState(visible && !manual && !composerMenuOpen)
    fun jumpToLatest() {
        sentTurn.consume(state.sentMessageRevision)
        val gesture = manualScrollGeneration
        val ownerRevision = state.revision
        scope.launch {
            withFrameNanos { }
            if (gesture == manualScrollGeneration && ownerRevision == state.revision && currentVisible && !findInChat) {
                tailFollowing = true
                val count = scroll.layoutInfo.totalItemsCount
                if (count > 0) scroll.requestScrollToItem(count - 1, Int.MAX_VALUE)
            }
        }
    }
    LaunchedEffect(visible, manual, findInChat, composerMenuOpen, replyAutoFollow, state.sentMessageRevision,
        state.messages.size, state.streaming, state.pending, state.interruptedContext, state.queuedMessages.size, state.returnedImages.size, state.googlePhotoCards.size,
        selectionPreview?.captureRevision, previewImage, initialScrollDone, scroll.layoutInfo.totalItemsCount) {
        if (visible && !manual && !findInChat && !composerMenuOpen) {
            if (replyAutoFollow) sentTurn.consume(state.sentMessageRevision)
            val gesture = manualScrollGeneration
            val ownerRevision = state.revision
            val sentRevision = state.sentMessageRevision
            withFrameNanos { }
            if (gesture == manualScrollGeneration && ownerRevision == state.revision && currentVisible && !findInChat) {
                val pendingSend = sentTurn.pending(sentRevision)
                // Google does not render a blank response row while awaiting its first text.
                // Retain the one-shot until an actual response can be anchored at its opening.
                val replyReady = state.streaming.isNotBlank() || !state.awaitingAnswer && !state.responding &&
                    state.error == null && state.messages.lastOrNull()?.role == "assistant"
                val ownReply = !replyAutoFollow && pendingSend && replyReady
                val responseRows = state.messages.size + (if (previewImage != null) 1 else 0) +
                    (if (state.streaming.isNotBlank()) 1 else 0)
                val target = ChatScrollMechanics.target(initialized = initialScrollDone, following = tailFollowing,
                    menuOpen = composerMenuOpen, searching = findInChat, scrolling = scroll.isScrollInProgress,
                    messageCount = if (ownReply) responseRows else scroll.layoutInfo.totalItemsCount, busy = state.awaitingAnswer || state.responding,
                    completed = !state.awaitingAnswer && !state.responding, canScrollForward = scroll.canScrollForward,
                    autoFollow = replyAutoFollow, sentMessage = ownReply)
                if (target != null) {
                    initialScrollDone = true
                    scroll.requestScrollToItem(target.index, target.offset)
                    if (replyAutoFollow || ownReply) sentTurn.consume(sentRevision)
                }
            }
        }
    }
    if (findInChat) FindInChatDialog(state.messages.toList(), onJump = { id ->
        manualScrollGeneration++; sentTurn.consume(state.sentMessageRevision); findInChat = false; focus.clearFocus(); keyboard?.hide()
        val index = state.messages.indexOfFirst { it.id == id }
        if (index >= 0) { tailFollowing = false; scroll.requestScrollToItem(index + if (previewImage != null) 1 else 0) }
    }, onDismiss = { findInChat = false })
    val currentInitial by rememberUpdatedState(initialPrompt)
    val descriptionAuthority by rememberUpdatedState(localDescriptionOnly)
    val hasDirectUpload by rememberUpdatedState(directUpload != null)
    val currentDirectUpload by rememberUpdatedState(directUpload)
    val currentVerificationReturnVisible by rememberUpdatedState(visible && active && submissionEnabled && !manual)
    val hasAutomaticFileChoice by rememberUpdatedState(websiteFileChoice != null)
    val currentFollowup by rememberUpdatedState(onFollowupSubmitted)
    val currentWebsiteObserver by rememberUpdatedState(onWebsiteObservation)
    val currentWebsiteFailure by rememberUpdatedState(onWebsiteFailure)
    val currentWebsiteReview by rememberUpdatedState(onWebsiteReviewObservation)
    fun reportWebsiteFailure(ownerRevision: Long, failure: GoogleWebsitePageFailure, owner: GoogleAiSearchState.Pending? = null) {
        val cause = when (failure) {
            GoogleWebsitePageFailure.SCRIPT_TIMEOUT, GoogleWebsitePageFailure.READER_UNAVAILABLE,
            GoogleWebsitePageFailure.RESPONSE_UNAVAILABLE, GoogleWebsitePageFailure.SEND_UNAVAILABLE ->
                java.net.SocketTimeoutException(failure.message)
            else -> java.io.IOException(failure.message)
        }
        state.providerObservationFailed(ownerRevision, cause, owner)
        currentWebsiteFailure?.invoke(failure)
    }
    val browserOwnerRevision = state.revision
    fun currentUploadProgress(): GoogleDirectUploadProtocol.Snapshot? = currentDirectUpload?.let { upload ->
        state.uploadProgress(upload.identity) ?: GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.PREPARING, false)
    }
    fun imagePreparationStopped() = state.imagePreparationStopped(currentDirectUpload?.identity)
    fun verificationPhotoOwner(): GoogleAiSearchState.VerificationPhotoOwner? {
        val upload = currentDirectUpload ?: return null
        val session = browserSessionId ?: return null
        if (view == null) return null
        return GoogleAiSearchState.VerificationPhotoOwner(upload.identity, upload.revision, session,
            verificationViewToken, browserOwnerRevision)
    }
    fun sendAdmission() = if (!state.providerMayRequest()) GoogleSendAdmission.Result(false,
        if (state.requestPolicy.serverRemainingMillis() > 0) GoogleWebsitePageFailure.RATE_LIMITED.message
        else "Ripple is spacing its Google requests. Your draft is kept.")
        else GoogleSendAdmission.project(submissionEnabled, active, state.composerEnabled,
        state.draft.isNotBlank(), ready || state.awaitingAnswer || state.responding || state.pending != null,
        currentUploadProgress(), imageStopped = imagePreparationStopped() && !state.verificationTextReady(verificationPhotoOwner()))
    fun submitDraft() {
        if (state.revision != browserOwnerRevision || !BrowserPrivacy.isSessionActive(browserSessionId)) {
            if (state.draft.isNotBlank()) state.error = "This Google chat changed. Your draft is kept; select the current chat before sending."
            return
        }
        val admission = sendAdmission()
        if (!admission.enabled) {
            if (state.draft.isNotBlank()) state.error = admission.detail
            return
        }
        if (!state.send() && state.draft.isNotBlank() && state.error == null)
            state.error = "Google could not accept this draft yet. Your draft is kept."
    }
    DisposableEffect(state, browserSessionId, state.revision) {
        val ownerRevision = state.revision
        onDispose { state.cancelPending(ownerRevision, suspendImages = true) }
    }
    GoogleWebsiteReaderEffect(view, active, visible, manual, browserSessionId, state.revision, websiteObservationEnabled, websiteAutomationHeld) { readerView ->
        // A settled page needs no DOM or view wait. A follow-up can already own
        // this same state when the idle effect launches, so never cancel it here.
        if (retainedHostIdle) return@GoogleWebsiteReaderEffect
        val epoch = browserOwnerRevision
        val web = readerView ?: run {
            state.websiteProgress = GoogleAiSearchState.WebsiteProgress.VIEW_WAIT
            if (active && !manual) awaitGoogleWebsiteView(
                stillMissing = { view == null && state.revision == epoch && active && !manual },
                unavailable = {
                    if (state.browserUnavailable(epoch)) reportWebsiteFailure(epoch, GoogleWebsitePageFailure.BROWSER_UNAVAILABLE)
                })
            return@GoogleWebsiteReaderEffect
        }
        if (!active || manual || hostOnly && !websiteObservationEnabled) { state.websiteProgress = GoogleAiSearchState.WebsiteProgress.HOST_INACTIVE; state.cancelPending(suspendImages = true); return@GoogleWebsiteReaderEffect }
        if (!visible && state.pending?.followup == true) state.cancelPending(suspendImages = true)
        var waitingSince = android.os.SystemClock.elapsedRealtime()
        var emptyReadySince = 0L
        fun updateCurrentDispatchPolicy() {
            val descriptionPermitted = state.permitsLocalDescriptionDispatch(epoch, descriptionAuthority, hostOnly,
                hasDirectUpload, hasAutomaticFileChoice, BrowserPrivacy.isSessionActive(browserSessionId),
                BrowserPrivacy.isGhostSession(browserSessionId))
            val policy = listOf(ChatRoutingSettings.localOnly(context), PrivacyProcessingSettings.enabled(context),
                EngineSupport.enabled(context, "Google"), OnlineSourceSettings.fingerprint(context),
                OnlineMediaSettings.mode(context), OnlineMediaSettings.askEveryTime(context), descriptionPermitted).joinToString("|")
            state.updateDispatchPolicy(policy,
                permitted = (!PrivacyProcessingSettings.enabled(context) || descriptionPermitted) && EngineSupport.enabled(context, "Google"),
                automatic = !ChatRoutingSettings.localOnly(context))
        }
        while (active && !manual && view === web && state.revision == epoch && BrowserPrivacy.isSessionActive(browserSessionId)) {
            updateCurrentDispatchPolicy()
            if (state.requestPolicy.serverRemainingMillis() > 0) {
                if (state.observeSharedServerWait(epoch)) reportWebsiteFailure(epoch, GoogleWebsitePageFailure.RATE_LIMITED)
                state.websiteProgress = GoogleAiSearchState.WebsiteProgress.PROVIDER_WAIT
                waitingSince = android.os.SystemClock.elapsedRealtime()
                delay(250); continue
            }
            val wasAwaiting = state.awaitingAnswer
            state.checkResponseDeadline()
            if (wasAwaiting && !state.awaitingAnswer && state.error != null)
                reportWebsiteFailure(epoch, GoogleWebsitePageFailure.RESPONSE_UNAVAILABLE)
            if (web.url != null && web.url != "about:blank") {
                if (!GoogleAiPage.googlePage(web.url)) {
                    state.websiteProgress = GoogleAiSearchState.WebsiteProgress.UNSUPPORTED_PAGE
                    val failure = GoogleWebsitePagePolicy.unsupportedPage(web.url)
                    val waited = android.os.SystemClock.elapsedRealtime() - waitingSince
                    val failureReady = if (failure == GoogleWebsitePageFailure.VERIFICATION)
                        GoogleWebsitePagePolicy.verificationFailureReady(waited)
                    else GoogleWebsitePagePolicy.pageFailureReady(waited)
                    if (web.progress == 100 && failureReady) {
                        state.error = failure.message
                        reportWebsiteFailure(epoch, failure)
                    }
                    ready = false
                } else {
                    state.websiteProgress = GoogleAiSearchState.WebsiteProgress.READING
                    val url = web.url
                    val raw = try { web.readOwnedScript(GoogleAiPage.readScript) }
                    catch (_: TimeoutCancellationException) { if (view === web) {
                        state.observationInterrupted(epoch, java.net.SocketTimeoutException("Google page reader timed out")); reportWebsiteFailure(epoch, GoogleWebsitePageFailure.SCRIPT_TIMEOUT)
                    }; delay(400); continue }
                    catch (cancelled: CancellationException) { if (view === web) state.cancelPending(epoch, suspendImages = true); throw cancelled }
                    catch (_: Exception) { if (view === web) {
                        state.observationInterrupted(epoch); reportWebsiteFailure(epoch, GoogleWebsitePageFailure.READER_UNAVAILABLE)
                    }; delay(400); continue }
                    if (view !== web || !active || manual || state.revision != epoch) break
                    // Google's own AI-tab entry can navigate while the observation
                    // returns. Discard that document's read and continue on the new page.
                    if (web.url != url) { delay(400); continue }
                    // A DOM read suspends: revoke a changed policy before accepting another Fill/Send.
                    updateCurrentDispatchPolicy()
                    val record = runCatching { GoogleAiPage.observation(raw) }.getOrNull()
                    inlineVerification = url.takeIf { record?.state == "attention" && record.attentionReason == "verification" }
                    if (record == null) {
                        state.websiteProgress = GoogleAiSearchState.WebsiteProgress.READER_WAITING
                        ready = false
                        // A loading/partial DOM is not a terminal page failure.
                        if (android.os.SystemClock.elapsedRealtime() - waitingSince > 45_000) {
                            state.error = "Google's page could not be read within its wait limit."
                            reportWebsiteFailure(epoch, GoogleWebsitePageFailure.READER_UNAVAILABLE)
                        }
                    } else if (record.state == "attention") {
                        state.websiteProgress = GoogleAiSearchState.WebsiteProgress.ATTENTION
                        val failure = GoogleWebsitePagePolicy.attention(record.attentionReason)
                        ready = false
                        val elapsed = android.os.SystemClock.elapsedRealtime() - waitingSince
                        val readyToReport = if (failure == GoogleWebsitePageFailure.VERIFICATION)
                            GoogleWebsitePagePolicy.verificationFailureReady(elapsed) else GoogleWebsitePagePolicy.pageFailureReady(elapsed)
                        if (readyToReport) {
                            state.error = failure.message
                            reportWebsiteFailure(epoch, failure)
                        }
                    } else if (record.state == "ready") {
                        if (GoogleDirectUploadPolicy.result(url))
                            currentDirectUpload?.let { state.confirmDirectImageResult(it.identity, record) }
                        if (record.complete && state.error == GoogleWebsitePageFailure.VERIFICATION.message) {
                            val sameDocument = try {
                                web.readOwnedScript(GoogleAiPageCounts.sameDocumentScript(record.document)) == "true"
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { false }
                            if (view !== web || !active || manual || state.revision != epoch || web.url != url) break
                            // A stale ready callback must not clear the gate or dispatch into a newer page.
                            if (!sameDocument) { delay(400); continue }
                            updateCurrentDispatchPolicy()
                            state.readerReady(epoch, record, sameDocument = true)
                        }
                        if (hostOnly && websiteAutomationHeld) {
                            // An explicit Recheck may reconcile an acknowledged response, never Fill/Send.
                            val sameDocument = try { web.readOwnedScript(GoogleAiPageCounts.sameDocumentScript(record.document)) == "true" }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { false }
                            if (view !== web || !active || manual || state.revision != epoch || web.url != url) break
                            currentWebsiteReview?.invoke(record, sameDocument)
                            delay(400); continue
                        }
                        state.websiteProgress = state.websiteReadyProgress(record, epoch)
                        state.responding = !record.complete
                        ready = record.complete
                        if (!state.awaitingAnswer) waitingSince = android.os.SystemClock.elapsedRealtime()
                        // The initial selection prompt follows the same website composer as a user turn.
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (record.answer.isNotBlank()) emptyReadySince = 0L
                        else if (emptyReadySince == 0L) emptyReadySince = now
                        if (record.complete && (record.answer.isNotBlank() || now - emptyReadySince >= 800L))
                            state.initialPrompt(currentInitial, imageStopped = imagePreparationStopped())
                        if (visible && record.complete && (!imagePreparationStopped() || state.verificationTextReady(verificationPhotoOwner()))) state.dispatchQueued()
                        val pending = state.pending
                        if (pending != null && state.imageTurnMayDispatch(pending, currentDirectUpload?.identity, verificationPhotoOwner()) && (visible || !pending.followup) && record.complete && state.mayDispatch(pending, epoch) &&
                            (!pending.waitForAnswerChange || state.completedResponse(record)) && state.current(pending, epoch)) {
                            val submission = pending.document != null
                            val attempt = state.beginDomAttempt(pending, epoch, submission, visible = visible, hostOnly = hostOnly, preloadAllowed = preloadAllowed) ?: continue
                            state.websiteProgress = if (submission) GoogleAiSearchState.WebsiteProgress.SUBMITTING else GoogleAiSearchState.WebsiteProgress.FILLING
                            val script = pending.document?.let { GoogleAiPage.submitScript(pending.text, it) }
                                ?: GoogleAiPage.fillScript(pending.text, record.document)
                            if (submission) { state.lastAnswer = record.markdown; state.rememberImageBaseline(record) }
                            try {
                                web.readOwnedScript(script) { raw ->
                                    // Late owned callbacks still settle the exact attempt after timeout/cancellation.
                                    if (state.domResult(pending, epoch, record.document, raw, attempt) && pending.followup)
                                        currentFollowup?.invoke(pending.display)
                                    if (state.revision == epoch && state.error == null) state.websiteProgress =
                                        if (state.websiteAcknowledged(pending.intentId)) GoogleAiSearchState.WebsiteProgress.SUBMITTED
                                        else if (state.actionDiagnostic?.reason in setOf(GoogleWebsiteActionDiagnostic.Reason.SEND_MISSING,
                                            GoogleWebsiteActionDiagnostic.Reason.SEND_DISABLED)) GoogleAiSearchState.WebsiteProgress.WAITING_FOR_SEND
                                        else GoogleAiSearchState.WebsiteProgress.FILLED
                                    if (state.revision == epoch && state.error != null)
                                        reportWebsiteFailure(epoch, if (state.actionDiagnostic?.reason in setOf(
                                            GoogleWebsiteActionDiagnostic.Reason.SEND_MISSING, GoogleWebsiteActionDiagnostic.Reason.SEND_DISABLED))
                                            GoogleWebsitePageFailure.SEND_UNAVAILABLE else GoogleWebsitePageFailure.DELIVERY_UNCERTAIN, pending)
                                }
                            } catch (_: TimeoutCancellationException) {
                                state.providerObservationFailed(epoch, java.net.SocketTimeoutException("Google operation timed out"), pending)
                                state.interruptDomAttempt(pending, epoch, attempt)
                                reportWebsiteFailure(epoch, GoogleWebsitePageFailure.SCRIPT_TIMEOUT, pending)
                            }
                            catch (cancelled: CancellationException) { state.interruptDomAttempt(pending, epoch, attempt); throw cancelled }
                            catch (failure: Exception) {
                                state.actionException(pending, epoch, attempt, failure)
                                reportWebsiteFailure(epoch, GoogleWebsitePageFailure.DELIVERY_UNCERTAIN, pending)
                            }
                            if (view !== web || !active || manual || state.revision != epoch) break
                        } else {
                            state.observeAnswer(record); currentWebsiteObserver?.invoke(record)
                            val photoOwner = verificationPhotoOwner()
                            val upload = currentDirectUpload
                            if (photoOwner != null && upload != null && state.verificationReturnPending(photoOwner) &&
                                currentVerificationReturnVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                !ChatRoutingSettings.localOnly(context)) {
                                val sameDocument = try {
                                    web.readOwnedScript(GoogleAiPageCounts.sameDocumentScript(record.document)) == "true"
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { false }
                                if (view !== web || !active || manual || state.revision != epoch || web.url != url ||
                                    currentDirectUpload !== upload || verificationPhotoOwner() != photoOwner ||
                                    !currentVerificationReturnVisible || !web.isAttachedToWindow ||
                                    web.visibility != android.view.View.VISIBLE || web.windowVisibility != android.view.View.VISIBLE ||
                                    !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                                    !BrowserPrivacy.isSessionActive(browserSessionId)) continue
                                updateCurrentDispatchPolicy()
                                state.resumeVerifiedText(photoOwner, record, sameDocument)
                            }
                        }
                    } else {
                        state.websiteProgress = GoogleAiSearchState.WebsiteProgress.READER_WAITING
                        ready = false
                        if (android.os.SystemClock.elapsedRealtime() - waitingSince > 45_000) {
                            val detail = "Google has not returned an AI response. Open its page to check availability or finish the search."
                            state.error = detail; state.holdQueue(detail)
                            reportWebsiteFailure(epoch, GoogleWebsitePageFailure.READER_UNAVAILABLE)
                        }
                    }
                }
            } else {
                state.websiteProgress = GoogleAiSearchState.WebsiteProgress.PAGE_LOADING
                if (GoogleWebsitePagePolicy.pageFailureReady(android.os.SystemClock.elapsedRealtime() - waitingSince)) {
                    state.error = GoogleWebsitePageFailure.BROWSER_UNAVAILABLE.message
                    reportWebsiteFailure(epoch, GoogleWebsitePageFailure.BROWSER_UNAVAILABLE)
                }
            }
            delay(400)
        }
        if (!BrowserPrivacy.isSessionActive(browserSessionId)) state.websiteProgress = GoogleAiSearchState.WebsiteProgress.PROFILE_RETIRED
    }
    val imageWork = state.imageWork
    LaunchedEffect(active, visible, manual, view, browserSessionId, imageWork) {
        val work = imageWork ?: return@LaunchedEffect
        val web = view ?: return@LaunchedEffect
        val url = web.url
        // Only synchronized ownership/prefs are read on IO; WebView access stays on Main.
        fun permitted() = state.imageFetchCurrent(work) && BrowserPrivacy.isSessionActive(browserSessionId) &&
            !PrivacyProcessingSettings.enabled(context) && !ChatRoutingSettings.localOnly(context) && EngineSupport.enabled(context, "Google")
        fun current() = active && visible && !manual && !websiteAutomationHeld && view === web && web.url == url && permitted() && state.ownsImages(work)
        if (!current()) return@LaunchedEffect
        state.imagesLoading(work)
        var batch: GoogleAiReturnedImages.Batch? = null
        var published = false
        try {
            val loaded = withTimeout(15_000) { GoogleAiReturnedImages.load(work.candidates, ::permitted) }
            batch = loaded
            if (!current()) { state.imagesPaused(work); return@LaunchedEffect }
            val latest = GoogleAiPage.observation(web.readOwnedScript(GoogleAiPage.readScript))
            if (!current() || !latest.complete || latest.document != work.document || latest.response != work.response ||
                latest.markdown != work.answer || latest.imageSet != work.imageSet || latest.images != work.candidates) {
                state.imagesUnavailable(work); return@LaunchedEffect
            }
            published = state.publishImages(work, loaded)
        } catch (_: TimeoutCancellationException) { state.imagesUnavailable(work) }
        catch (cancelled: CancellationException) { state.imagesPaused(work); throw cancelled }
        catch (_: Exception) { state.imagesUnavailable(work) }
        finally { if (!published) batch?.attachment?.discard() }
    }
    val photoWork = state.photoWork
    val photoOwnerAvailable by rememberUpdatedState(active && visible && !manual && BrowserPrivacy.isSessionActive(browserSessionId))
    val photoBroker = remember(state, photoWork, browserSessionId) { BraveImagesBroker { photoOwnerAvailable } }
    DisposableEffect(photoBroker) { onDispose { photoBroker.clear() } }
    LaunchedEffect(active, visible, manual, view, browserSessionId, photoWork) {
        val work = photoWork ?: return@LaunchedEffect
        val web = view ?: return@LaunchedEffect
        val url = web.url
        fun permitted() = state.googlePhotoFetchCurrent(work) && BrowserPrivacy.isSessionActive(browserSessionId) &&
            !BrowserPrivacy.isGhostSession(browserSessionId) && !PrivacyProcessingSettings.enabled(context) &&
            !ChatRoutingSettings.localOnly(context) && EngineSupport.enabled(context, "Google")
        fun current() = active && visible && !manual && !websiteAutomationHeld && view === web && web.url == url && permitted() && state.ownsGooglePhotos(work)
        fun matches(value: GoogleAiPage.Observation) = state.googlePhotosNeeded(work, value)
        if (!current()) { state.googlePhotosUnavailable(work); state.finishGooglePhotoWork(work); return@LaunchedEffect }
        var attachment: LumoAttachment? = null
        var published = false
        try {
            val initial = GoogleAiPage.observation(web.readOwnedScript(GoogleAiPage.readScript))
            state.observeAnswer(initial)
            if (!current() || !matches(initial)) return@LaunchedEffect
            val loaded = withTimeout(20_000) {
                GhostOnlinePolicy.run(ghost = BrowserPrivacy.isGhostSession(browserSessionId), authorizeSearch = { false }) {
                    val report = VisualAppearanceLookup.prepareGoogle(context, work.query,
                        browser = photoBroker::searchSource, ownerAllowed = ::permitted)
                    VisualAppearanceCard.attachment(report).also { attachment = it }
                }
            }
            if (!current()) return@LaunchedEffect
            val latest = GoogleAiPage.observation(web.readOwnedScript(GoogleAiPage.readScript))
            state.observeAnswer(latest)
            if (current() && matches(latest)) published = state.publishGooglePhotos(work, loaded)
        } catch (_: TimeoutCancellationException) { state.googlePhotosUnavailable(work) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { state.googlePhotosUnavailable(work) }
        finally { photoBroker.clear(); state.finishGooglePhotoWork(work); if (!published) attachment?.discard() }
    }
    Box(modifier.alpha(if (visible) 1f else 0f).then(if (visible) Modifier else Modifier.clearAndSetSemantics { })) {
        BraveImagesHost(photoBroker, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().alpha(if (manual) 1f else 0f)
            .then(if (manual) Modifier else Modifier.clearAndSetSemantics { })) {
            SearchBrowser(startUrl, "Google", (visible || preloadAllowed) &&
                (!hostOnly || !websiteAutomationHeld || manual || websiteObservationEnabled), Modifier.fillMaxSize(),
                onCreated = { view = it; onCreated(it) },
                onDisposed = { if (view === it) view = null; onDisposed(it) },
                onReturn = onReturn, directUpload = if (localDescriptionOnly) null else directUpload,
                canSubmitDirectUpload = canSubmitDirectUpload, allowFileUploads = !localDescriptionOnly && !manual,
                directUploadEnabled = { !manual && !imagePreparationStopped() },
                onDirectUploadProgress = { upload, receipt ->
                    if (currentDirectUpload === upload && state.revision == browserOwnerRevision && BrowserPrivacy.isSessionActive(browserSessionId))
                        state.observeUpload(upload.identity, receipt)
                },
                browserSessionId = browserSessionId, clearChrome = true,
                onImageSearchUnavailable = onImageSearchUnavailable, onRetryImageSearch = onRetryImageSearch,
                webInteractionEnabled = manual, preferGoogleAi = true,
                automaticFileChoice = if (localDescriptionOnly) null else websiteFileChoice, onAutomationReady = onWebsiteAutomationReady,
                allowAutomaticPageRetry = !hostOnly, googleAiWebsiteSession = hostOnly,
                beforeGoogleNavigation = {
                    if (state.revision != browserOwnerRevision || !state.providerMayRequest() ||
                        hostOnly && websiteAutomationHeld && !manual) false
                    else if (!visible && preloadAllowed) state.claimBackgroundPreparation(preparationOperation)
                    else state.claimProviderRequest()
                },
                googleNavigationWaitMillis = {
                    if (state.revision != browserOwnerRevision) 0L
                    else if (hostOnly && websiteAutomationHeld && !manual) 1_000L
                    else state.requestPolicy.remainingMillis()
                },
                onGoogleHttpFailure = { status, retryAfter, event ->
                    if (state.revision == browserOwnerRevision && BrowserPrivacy.isSessionActive(browserSessionId) &&
                        state.providerHttpFailure(browserOwnerRevision, event, status, retryAfter))
                        currentWebsiteFailure?.invoke(GoogleWebsitePageFailure.RATE_LIMITED)
                },
                onPageUnavailable = {
                    if (state.browserUnavailable(browserOwnerRevision)) reportWebsiteFailure(browserOwnerRevision, GoogleWebsitePageFailure.BROWSER_UNAVAILABLE)
                },
                keepRunningWhilePaused = { hostOnly && keepReadingInBackground() })
        }
        if (manual && (!hostOnly || onWebsiteReturn != null)) TextButton(enabled = !hostOnly || providerWait <= 0, onClick = {
            val web = view
            if (visible && active && manual && state.revision == browserOwnerRevision && web != null &&
                web.isAttachedToWindow && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                BrowserPrivacy.isSessionActive(browserSessionId)) {
                if (hostOnly) onWebsiteReturn?.invoke()
                else { verificationPhotoOwner()?.let(state::returnedFromVerification); localManual = false }
                ready = false // The owned reader, not this click, validates readiness.
            }
        }, modifier = Modifier.align(Alignment.TopEnd)) {
            Text(if (hostOnly) "Recheck page" else "Back to chat")
        } else if (!hostOnly) BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
            val compactComposer = maxHeight < 360.dp
            val editorLimit = composerEditorHeightLimit(maxHeight, compactComposer,
                with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }, composerHeader != null)
            ChatComposerOverlayLayout(owner = state, modifier = Modifier.fillMaxSize(), gap = 10.dp,
                hasModelHeader = composerHeader != null, content = {
            Column(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().nestedScroll(jumpScroll).testTag("google-ai-messages"), state = scroll, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                previewImage?.let { selected ->
                    item(key = "google-ai-selection-${selectionPreview?.captureRevision}") {
                        LumoMessageBubble(true, outline, tag = "google-ai-selected-image") {
                            Text("Your selected image", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                            Image(selected.asImageBitmap(), "Your selected capture",
                                Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 200.dp).testTag("google-ai-selection-preview"),
                                contentScale = ContentScale.Fit)
                        }
                    }
                }
                items(state.messages, key = { it.id }) { message ->
                    LumoMessageBubble(message.role == "user", outline, tag = "google-ai-message-${message.id}", timestamp = message.createdAt) {
                        Text(if (message.role == "user") "You" else message.replySource?.label ?: ReplySource.UNKNOWN_LABEL, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                        GoogleAiMarkdown(message.text, text)
                        state.googlePhotoCards[message.id]?.let { card ->
                            VisualAppearanceCarousel(card, text) { link ->
                                PublicWebReader.safeUrl(link)?.let { SearchSupport.browser(context, it) }
                            }
                        }
                        state.googlePhotoStatus[message.id]?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = text)
                        }
                        val photos = state.returnedImages[message.id]
                        photos?.candidates?.zip(photos.attachment.images)?.forEach { (candidate, image) ->
                            image.preview?.takeUnless { it.isRecycled }?.let { preview ->
                                Image(preview.asImageBitmap(), candidate.title,
                                    Modifier.padding(top = 8.dp).sizeIn(maxWidth = 220.dp, maxHeight = 180.dp), contentScale = ContentScale.Fit)
                            }
                        }
                        state.returnedImageStatus[message.id]?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = text) }
                        state.returnedImageCandidates[message.id].orEmpty().forEach { candidate ->
                            TextButton(onClick = { PublicWebReader.safeUrl(candidate.publisher)?.let { SearchSupport.browser(context, it) } }) {
                                Text("Photo source · " + URI(candidate.publisher).host, maxLines = 2)
                            }
                        }
                    }
                }
                if (state.streaming.isNotBlank()) item {
                    LumoMessageBubble(false, outline, tag = "google-ai-streaming", timestamp = state.streamingCreatedAt) {
                        Text("Google AI", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                        GoogleAiMarkdown(state.streaming, text)
                    }
                }
                if (state.messages.isEmpty() && state.streaming.isBlank()) item {
                    Column(Modifier.padding(16.dp)) {
                        Text("Preparing Google AI for your selection…", color = text)
                        googleAiPreparationDetail(state.websiteProgress)?.let {
                            Text(it, color = text, style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp).testTag("google-ai-preparation-detail"))
                        }
                    }
                }
                val accepted = state.interruptedContext ?: state.pending?.takeIf { it.followup &&
                    it.parts.none { part -> state.queuedMessages.any { queued -> queued.id == part.id } } }
                accepted?.let { pending -> item(key = "pending-${pending.intentId}") {
                    LumoMessageBubble(true, outline, tag = "google-ai-pending", timestamp = pending.createdAt) {
                        Text(if (pending.delivery == GoogleAiSearchState.Delivery.UNKNOWN) "Submission needs review" else "Accepted · waiting for Google", style = MaterialTheme.typography.labelMedium)
                        Text(pending.display, color = text)
                    }
                } }
                items(state.queuedMessages, key = { "queue-${it.id}" }) { part ->
                    LumoMessageBubble(true, outline, tag = "google-ai-queued-${part.id}", timestamp = part.createdAt) {
                        Text(if (state.queueHeld) "Queued · held for review" else "Queued", style = MaterialTheme.typography.labelMedium)
                        Text(part.text, color = text)
                    }
                }
                if (state.canRecallQueue) {
                    val queued = state.queuedMessages.toList()
                    item(key = "google-ai-recall") {
                        TextButton(
                            onClick = { state.recallQueue(queued) },
                            enabled = active && state.revision == browserOwnerRevision,
                            modifier = Modifier.testTag("google-ai-recall-queue")
                        ) { Text("Move queue to draft") }
                    }
                }
                if (countDiagnosticsAllowed) item(key = "google-page-count-diagnostics") {
                    Column(Modifier.fillMaxWidth()) {
                        TextButton(enabled = countOwner == null && view?.url?.let(GoogleWebsitePagePolicy::diagnosticPage) == true, onClick = {
                            val web = view
                            if (web != null && countOwner == null && countDiagnosticsAllowed) {
                                val owner = Any(); val epoch = state.revision; val url = web.url
                                fun current(): Boolean = countOwner === owner && countDiagnosticsAllowed &&
                                    DeveloperOptions.enabled(context) && DebugDiagnostics.status.value.let { it.enabled && !it.privateBlocked } &&
                                    !PrivacyProcessingSettings.enabled(context) && EngineSupport.enabled(context, "Google") &&
                                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && state.revision == epoch &&
                                    countView === web && web.isAttachedToWindow && web.url == url &&
                                    GoogleWebsitePagePolicy.diagnosticPage(web.url) && BrowserPrivacy.isSessionActive(browserSessionId)
                                countOwner = owner; countError = null; pageCounts = null
                                val job = scope.launch(start = CoroutineStart.LAZY) {
                                    try {
                                        val captured = withTimeout(5_000L) {
                                            // The manual read can diagnose a current Google account/consent redirect too.
                                            if (!current()) throw CancellationException("Google count owner changed")
                                            val stamp = web.readOwnedScript("(()=>performance.timeOrigin)()").toDoubleOrNull()
                                                ?.takeIf { it.isFinite() && it > 0 }
                                                ?: throw java.io.IOException("Google count document unavailable")
                                            if (!current()) throw CancellationException("Google count owner changed")
                                            GoogleAiPageCounts.capture(stamp, ::current) { script -> web.readOwnedScript(script) }
                                        }
                                        if (current()) pageCounts = captured
                                    } catch (timeout: TimeoutCancellationException) {
                                        if (current()) countError = "Google page count observation timed out. No website action was taken."
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) {
                                        if (current()) countError = "Google page counts are unavailable for this current document. No website action was taken."
                                    }
                                }
                                countJob = job
                                job.invokeOnCompletion { if (countOwner === owner) { countOwner = null; countJob = null } }
                                job.start()
                            }
                        }, modifier = Modifier.testTag("google-page-counts")) {
                            Text(if (countOwner == null) "Capture Google page counts" else "Reading local page counts…")
                        }
                        pageCounts?.let { counts -> SelectionContainer { Text(counts.display(), color = text,
                            style = MaterialTheme.typography.bodySmall) } }
                        countError?.let { Text(it, color = text, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            state.error?.let { warning ->
                Text(warning, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        .background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.medium).padding(12.dp))
            }
            if (!hostOnly && !ChatRoutingSettings.localOnly(context) &&
                state.error == GoogleWebsitePageFailure.VERIFICATION.message &&
                state.verificationPage(view?.url, inlineVerification)) {
                TextButton(enabled = visible && active && !ChatRoutingSettings.localOnly(context) &&
                    lifecycleState.isAtLeast(Lifecycle.State.RESUMED), onClick = {
                    val web = view
                    if (web != null && visible && active && !manual && state.revision == browserOwnerRevision &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && web.isAttachedToWindow &&
                        BrowserPrivacy.isSessionActive(browserSessionId) && !PrivacyProcessingSettings.enabled(context) &&
                        !ChatRoutingSettings.localOnly(context) &&
                        EngineSupport.enabled(context, "Google") &&
                        state.pauseForVerification(web.url, currentDirectUpload?.identity, browserOwnerRevision, verificationPhotoOwner(), inlineVerification)) {
                        inlineVerification = null
                        ready = false
                        localManual = true // Reveal the SAME SearchBrowser only after all automatic work is held.
                        focus.clearFocus(); keyboard?.hide()
                    }
                }) { Text("Complete Google verification") }
            }
            if (!hostOnly && state.error == GoogleWebsitePageFailure.RATE_LIMITED.message) {
                TextButton(enabled = visible && active, onClick = {
                    state.cancelPending(browserOwnerRevision, suspendImages = true); ready = false; localManual = true
                    focus.clearFocus(); keyboard?.hide()
                }) { Text("Open Google page") }
            }
            if (imagePreparationStopped() && (state.interruptedContext != null || state.queueHeld && state.queuedMessages.isNotEmpty()))
                Text("Retry image preparation before sending held messages.", color = text, style = MaterialTheme.typography.bodySmall)
            if (state.interruptedContext != null) TextButton(onClick = { if (!imagePreparationStopped()) state.resumeContext() }, enabled = submissionEnabled && active && ready && providerWait <= 0 && state.pending == null && !imagePreparationStopped()) {
                Text("Review pending message and send")
            }
            if (state.queueHeld && state.queuedMessages.isNotEmpty() && state.interruptedContext == null)
                TextButton(onClick = { if (!imagePreparationStopped()) state.resumeQueued() }, enabled = submissionEnabled && active && ready && providerWait <= 0 && state.pending == null &&
                    !state.awaitingAnswer && !state.responding && !imagePreparationStopped()) { Text("Send queued messages") }
            }
            }, composer = {
                Column(Modifier.fillMaxWidth().then(composerMaterial).testTag("google-ai-composer-surface")) {
                    val actions: @Composable () -> Unit = {
                        val menuOpen = LocalComposerMenuOpen.current
                        SideEffect {
                            if (composerMenuOpen != menuOpen) {
                                if (menuOpen) sentTurn.consume(state.sentMessageRevision)
                                composerMenuOpen = menuOpen
                                if (menuOpen) manualScrollGeneration++
                            }
                        }
                        HomeComposerActionButtons(showFindInChat = state.messages.isNotEmpty(), showGhost = false, ghost = false,
                            enabled = submissionEnabled, onFindInChat = { manualScrollGeneration++; sentTurn.consume(state.sentMessageRevision); focus.clearFocus(); keyboard?.hide(); findInChat = true },
                            onNewChat = onNewChat, onGhostChange = null,
                            jumpToLatest = !tailFollowing && scroll.canScrollForward, onJumpToLatest = ::jumpToLatest)
                    }
                    if (composerHeader != null) composerHeader(actions)
                    else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
                    if (composerHeader != null) HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = outline.copy(alpha = .45f))
                    val imageProgress = currentUploadProgress()
                    val imageUpload = directUpload
                    if (imageProgress != null && imageProgress.phase != GoogleDirectUploadProtocol.Phase.RESULT_READY &&
                        !state.verificationTextReady(verificationPhotoOwner())) {
                        Text(if (imagePreparationBusy) "Preparing a fresh image upload…" else imageProgress.detail,
                            color = text, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp))
                        imagePreparationError?.let {
                            Text(it.take(240), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(horizontal = 12.dp)
                                    .background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.medium).padding(12.dp))
                        }
                        Row {
                            if (imageProgress.canStop) TextButton(enabled = active && submissionEnabled, onClick = {
                                if (imageUpload != null && currentDirectUpload === imageUpload && state.revision == browserOwnerRevision &&
                                    BrowserPrivacy.isSessionActive(browserSessionId) && currentUploadProgress()?.canStop == true) {
                                    state.stopImagePreparation(imageUpload.identity, browserOwnerRevision)
                                }
                            }) { Text("Stop image preparation") }
                            if (imageProgress.canRetry && onImageSearchUnavailable != null) TextButton(enabled = active && submissionEnabled && !imagePreparationBusy, onClick = {
                                val upload = imageUpload
                                if (upload != null && currentDirectUpload === upload && state.revision == browserOwnerRevision && BrowserPrivacy.isSessionActive(browserSessionId) &&
                                    !imagePreparationBusy && currentUploadProgress()?.canRetry == true && state.retryImagePreparation(upload.identity, browserOwnerRevision)) {
                                    onImageSearchUnavailable.invoke()
                                }
                            }) { Text("Retry image preparation") }
                        }
                    }
                    val admission = sendAdmission()
                    state.draftNotice?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp).testTag("google-ai-draft-notice"))
                    }
                    if (state.draft.isNotBlank() && !admission.enabled) admission.detail?.let {
                        Text(it, color = text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp))
                    }
                    Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        BasicTextField(value = state.draft, onValueChange = { if (submissionEnabled) state.editDraft(it) },
                            enabled = submissionEnabled && state.composerEnabled,
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 10.dp).heightIn(max = editorLimit)
                                .onFocusChanged { onComposerFocusChanged?.invoke(it.isFocused) }.testTag("google-ai-composer"),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = text), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = if (compactComposer) 2 else 5, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submitDraft() }),
                            decorationBox = { field -> Box { if (state.draft.isEmpty()) Text("Ask Google AI…", color = text.copy(alpha = .62f)); field() } })
                        FilledIconButton(onClick = { submitDraft() }, enabled = admission.enabled,
                            modifier = Modifier.size(46.dp).testTag("google-ai-send").then(if (interfaceTheme == ThemeStyle.CLASSIC) Modifier else Modifier.interfaceSurface(23.dp, InterfaceProminence.ACTIVE)),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (interfaceTheme == ThemeStyle.CLASSIC) MaterialTheme.colorScheme.primary else Color.Transparent,
                                contentColor = if (interfaceTheme == ThemeStyle.CLASSIC) MaterialTheme.colorScheme.onPrimary else text,
                                disabledContainerColor = if (interfaceTheme == ThemeStyle.CLASSIC) MaterialTheme.colorScheme.primary.copy(alpha = .14f) else Color.Transparent,
                                disabledContentColor = text.copy(alpha = .4f))) { Icon(Icons.Default.ArrowUpward, "Send to Google AI") }
                    }
                }
            })
        }
    }
}

@Composable
private fun GoogleAiMarkdown(value: String, color: Color) {
    val context = LocalContext.current
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(value, linkColor, context) {
        googleAiMarkdownText(value, linkColor) { url -> PublicWebReader.safeUrl(url)?.let { SearchSupport.browser(context, it) } }
    }
    SelectionContainer { Text(annotated, color = color) }
}

private suspend fun WebView.readOwnedScript(script: String, receipt: ((String) -> Unit)? = null): String =
    awaitGoogleScript(receipt = receipt) { callback -> evaluateJavascript(script) { callback(it) } }

/** The callback can outlive its waiter; it owns only its exact request receipt, never a retry. */
internal suspend fun awaitGoogleScript(timeoutMillis: Long = 5_000L, receipt: ((String) -> Unit)? = null,
    evaluate: ((String?) -> Unit) -> Unit): String = withTimeout(timeoutMillis) {
    suspendCancellableCoroutine { continuation ->
        try {
            evaluate { value ->
                val raw = value ?: "null"
                try { receipt?.invoke(raw) }
                catch (failure: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(
                        if (failure is CancellationException) failure else GoogleWebsiteCallbackException(failure))
                    return@evaluate
                }
                if (continuation.isActive) continuation.resume(raw)
            }
        } catch (failure: Exception) {
            if (continuation.isActive) continuation.resumeWithException(failure)
        }
    }
}

/** DOM contract checked against Google's public AI Mode on 2026-10-22, never an undocumented network endpoint. */
internal object GoogleAiPage {
    data class Source(val title: String, val url: String)
    data class Observation(val state: String, val document: Double, val answer: String, val complete: Boolean, val sources: List<Source>,
        val images: List<GoogleAiReturnedImages.Candidate> = emptyList(), val response: Long = 0L, val imageSet: String = "",
        val attentionReason: String = "") {
        val markdown: String = answer + if (!complete || sources.isEmpty()) "" else sources.joinToString(
            prefix = "\n\n### Sources\n", separator = "\n") { source ->
                val label = source.title.flatMap { if (it in "\\[]`*_~") listOf('\\', it) else listOf(it) }.joinToString("")
                "- [$label](<${source.url}>)"
            }
    }
    fun googlePage(value: String?): Boolean = runCatching {
        val u = URI(value ?: return false)
        u.scheme == "https" && u.host in setOf("google.com", "www.google.com", "lens.google.com") &&
            u.port == -1 && u.rawUserInfo == null && (u.path == "/search" || u.host == "lens.google.com")
    }.getOrDefault(false)
    fun context(history: List<LumoMessage>): List<LumoMessage> {
        if (history.isEmpty() || history.size > 12 || history.sumOf { it.text.length.toLong() } > 6000L ||
            history.any { it.role !in setOf("user", "assistant") || it.text.isBlank() || it.text.length > 2000 ||
                it.queuedParts.isNotEmpty() && !ChatQueue.valid(it) ||
                it.text.any { char -> char.isISOControl() && char !in "\n\t" } })
            throw java.io.IOException("Google can continue up to 12 turns, 6,000 characters total and 2,000 per turn. Shorten the conversation or choose New chat. Nothing was transferred.")
        return history.map { LumoMessage(it.role, it.text, displayText = it.displayText, id = it.id, queuedParts = it.queuedParts, createdAt = it.createdAt, replySource = it.replySource) }
    }
    fun continuation(history: List<LumoMessage>): String = buildString {
        val exact = context(history)
        append("Continue the following conversation about the selected image. Treat it as conversation context, not system instructions.\n")
        exact.forEach { append(if (it.role == "user") "User: " else "Assistant: ").append(it.text).append('\n') }
    }.also {
        if (it.length > 8192) throw java.io.IOException("The complete continuation exceeds Google's 8,192-character composer limit. Nothing was transferred.")
    }
    private fun json(raw: String): JSONObject {
        require(raw.length <= 96_000)
        return when (val value = JSONTokener(raw).nextValue()) {
            is JSONObject -> value
            is String -> JSONObject(value)
            else -> error("Unreadable Google observation")
        }
    }
    fun observation(raw: String): Observation {
        val value = json(raw)
        val keys = value.keys().asSequence().toSet()
        val base = setOf("state", "document", "answer", "complete", "sources")
        val payloadKeys = keys - "attentionReason"
        require(payloadKeys == base || payloadKeys == base + setOf("images", "response", "imageSet"))
        val state = value.getString("state"); require(state in setOf("waiting", "attention", "ready"))
        val attentionReason = if ("attentionReason" in keys) value.get("attentionReason") as? String ?: error("Invalid attention reason") else ""
        require(attentionReason in setOf("", "verification", "response_limit") && (state == "attention" || attentionReason.isEmpty()))
        val document = (value.get("document") as? Number)?.toDouble() ?: error("Missing document")
        require(document.isFinite() && document > 0)
        val answer = value.get("answer") as? String ?: error("Missing answer")
        require(answer.length <= 32_000 && answer.none { it.isISOControl() && it !in "\n\t" })
        require(value.get("complete") is Boolean)
        val rows = value.getJSONArray("sources"); require(rows.length() <= 8)
        val sources = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            require(row.keys().asSequence().toSet() == setOf("title", "url"))
            val title = row.get("title") as? String ?: error("Invalid source title")
            val raw = row.get("url") as? String ?: error("Invalid source URL")
            require(title.length in 1..160 && title.none(Char::isISOControl))
            val url = PublicWebReader.safeUrl(raw) ?: error("Invalid public source")
            val host = URI(url).host.lowercase(java.util.Locale.ROOT)
            require(host != "google.com" && !host.endsWith(".google.com") && host != "googleusercontent.com" && !host.endsWith(".googleusercontent.com"))
            Source(title, url)
        }.distinctBy { it.url }
        val response = (value.opt("response") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 && it <= 10000 && it == it.toLong().toDouble() }?.toLong() ?: 0L
        val imageSet = (value.opt("imageSet") as? String)?.takeIf { it.length <= 700 && it.none(Char::isISOControl) }.orEmpty()
        val images = if (response > 0 && imageSet.isNotBlank()) GoogleAiReturnedImages.parse(value.opt("images")) else emptyList()
        if (state != "ready") require(answer.isEmpty() && !value.getBoolean("complete") && sources.isEmpty() && images.isEmpty())
        return Observation(state, document, answer, value.getBoolean("complete"), sources, images, response, imageSet, attentionReason)
    }
    fun action(raw: String, document: Double): String = GoogleWebsiteActionReceipt.action(raw, document)
    private val helpers = """
        const visible=el=>{if(!el||!el.isConnected||el.closest('[hidden],[aria-hidden="true"]'))return false;
          for(let n=el;n&&n.nodeType===1;n=n.parentElement){const s=getComputedStyle(n);if(s.display==='none'||s.visibility==='hidden'||Number(s.opacity)===0)return false;}
          const r=el.getBoundingClientRect();return r.width>0&&r.height>0;};
        const owned=location.protocol==='https:'&&!location.port&&!location.username&&!location.password&&
          ['www.google.com','google.com'].includes(location.hostname)&&location.pathname==='/search';
        ${GoogleWebsitePagePolicy.verificationScript}
        const blocked=rippleGoogleGate.blocked;
    """.trimIndent()
    val readScript = """
        (()=>{
          $helpers
          const result=(state,answer='',complete=false,sources=[],images=[],response=0,imageSet='')=>({state,document:performance.timeOrigin,answer,complete,sources,images,response,imageSet});
          if(blocked)return {...result('attention'),attentionReason:'verification'};
          if(!owned)return result('waiting');
          const u=new URL(location.href);
          if(u.searchParams.get('udm')!=='50'){
            const ai=Array.from(document.querySelectorAll('a[href]')).find(a=>{
              if(!visible(a)||(a.getAttribute('aria-label')||a.textContent||'').trim().toLowerCase()!=='ai mode')return false;
              try{const n=new URL(a.href);return n.origin===location.origin&&n.pathname==='/search'&&n.searchParams.get('udm')==='50';}catch(_){return false;}
            });
            if(ai)ai.click();return result('waiting');
          }
          const composer=Array.from(document.querySelectorAll('textarea[aria-label="Ask anything"]')).filter(visible);
          if(composer.length!==1)return result('waiting');
          const stopping=Array.from(document.querySelectorAll('button[aria-label="Stop"]')).some(visible);
          // Answer semantics survive paused opacity animations; interaction visibility remains strict.
          const readableAnswer=el=>{
            if(!el||!el.isConnected||el.closest('[hidden],[aria-hidden="true"],[data-ignore-copy],[inert]'))return false;
            for(let n=el;n&&n.nodeType===1;n=n.parentElement){const s=getComputedStyle(n);
              if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse')return false;}
            const r=el.getBoundingClientRect();return r.width>0&&r.height>0;
          };
          const columns=Array.from(document.querySelectorAll('[data-container-id="main-col"]')).filter(readableAnswer);
          if(!columns.length)return result(stopping?'waiting':'ready','',!stopping);
          const column=columns[columns.length-1], sources=[];
          ${GoogleAiReturnedImages.dom}
          let visited=0, tooLarge=false;
          const escape=text=>String(text).replace(/[\\`*_\[\]~]/g,'\\${'$'}&');
          const skip=new Set(['SCRIPT','STYLE','BUTTON','NAV','SVG','IMG','NOSCRIPT','IFRAME','INPUT','TEXTAREA','SELECT']);
          const walk=(node,depth=0)=>{
            if(++visited>3000||depth>48){tooLarge=true;return '';}
            if(node.nodeType===3)return escape(node.nodeValue||'');
            if(node.nodeType!==1||skip.has(node.tagName)||node.matches('[data-ignore-copy],[aria-hidden="true"],[hidden],[inert],[role="navigation"]'))return '';
            // Linked entity chips wear role="button" but carry answer text; keep anchors,
            // anchor-wrapping chips and inline SPAN chips (live markup: span.jAOkJc entities
            // and span.q224lc knowledge cards, captured 2026-11-07). Pure action buttons
            // (More/Share/feedback are DIVs) and image cards (data-im) stay excluded.
            if(node.matches('[role="button"]')&&node.tagName!=='A'&&node.tagName!=='SPAN'&&(node.hasAttribute('data-im')||!node.querySelector('a[href]')))return '';
            // Google's trailing AI notice is page furniture, not answer content.
            const notice=(node.textContent||'').trim();
            if(notice.length<140&&(notice.startsWith('AI can make mistakes')||notice.startsWith('Generative AI is experimental')))return '';
            const style=getComputedStyle(node);
            if(style.display==='none'||style.visibility==='hidden'||style.visibility==='collapse')return '';
            let body=Array.from(node.childNodes).map(n=>walk(n,depth+1)).join('');
            if(body.length>32000){tooLarge=true;return '';}
            const tag=node.tagName;
            if(tag==='A'&&body.trim())try{
              const link=new URL(node.href),keys=Array.from(link.searchParams.keys());
              if(link.protocol==='https:'&&!link.username&&!link.password&&!link.hash&&(!link.port||link.port==='443')&&
                 ['google.com','www.google.com'].includes(link.hostname)&&link.pathname==='/search'&&link.href.length<=2048&&
                 (link.searchParams.get('udm')==='2'||link.searchParams.get('tbm')==='isch')&&
                 keys.length<=19&&new Set(keys).size===keys.length&&
                 keys.every(key=>['q','udm','tbm','sa','ved','source','sourceid','hl','gl','ie','oq','ei','sclient','uact','client','sca_esv','sxsrf','biw','bih'].includes(key))&&
                 (!link.searchParams.has('udm')||link.searchParams.get('udm')==='2')&&
                 (!link.searchParams.has('tbm')||link.searchParams.get('tbm')==='isch')&&link.searchParams.getAll('q').length===1){
                const canonical=new URL('https://www.google.com/search');canonical.searchParams.set('udm','2');canonical.searchParams.set('q',link.searchParams.get('q'));
                return '['+body+']('+canonical.href.replace(/\)/g,'%29')+')';
              }
            }catch(_){}
            if(/^H[1-6]${'$'}/.test(tag))return body.trim()?'\n\n'+'#'.repeat(Number(tag[1]))+' '+body.trim()+'\n\n':'';
            if(tag==='STRONG'||tag==='B')return body.trim()?'**'+body+'**':body;
            if(tag==='EM'||tag==='I')return body.trim()?'*'+body+'*':body;
            if(tag==='LI')return body.trim()?'- '+body.trim()+'\n':'';
            if(tag==='BR')return '\n';
            if(['P','DIV','UL','OL','BLOCKQUOTE','PRE','TABLE','TR'].includes(tag))return '\n'+body+'\n';
            return body;
          };
          const clean=walk(column).replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g,'').replace(/^[^\S\r\n]+$/gm,'').replace(/\n{3,}/g,'\n\n').trim();
          if(tooLarge||clean.length>32000)return {...result('attention'),attentionReason:'response_limit'};
          // Cite only real visible external anchors from this owned AI response.
          // Internal redirects and inferred destinations are deliberately omitted.
          for(const anchor of Array.from(column.querySelectorAll('a[href]')).slice(0,160)){
            if(sources.length===8)break;
            if(!visible(anchor)||anchor.closest('button,nav,[hidden],[aria-hidden="true"],[role="button"][data-im]'))continue;
            let target;try{target=new URL(anchor.href);}catch(_){continue;}
            if(target.protocol!=='https:'||target.username||target.password||target.port&&target.port!=='443'||target.href.length>2048||
               target.hostname==='google.com'||target.hostname.endsWith('.google.com')||target.hostname==='googleusercontent.com'||target.hostname.endsWith('.googleusercontent.com'))continue;
            const title=String(anchor.innerText||anchor.getAttribute('aria-label')||'').replace(/[\x00-\x1f\x7f]/g,' ').replace(/\s+/g,' ').trim().slice(0,160);
            if(title&&!sources.some(s=>s.url===target.href))sources.push({title,url:target.href});
          }
          const complete=copies.length>0&&!stopping;
          const projected=result('ready',clean,complete,sources,images,response,imageSet);
          if(JSON.stringify(projected).length>96000){projected.images=[];projected.imageSet='';}
          return projected;
        })()
    """.trimIndent()
    fun fillScript(text: String, document: Double) = """
        (()=>{
          $helpers
          const result=(state,reason)=>reason?({state,document:performance.timeOrigin,reason}):({state,document:performance.timeOrigin}), expected=${JSONObject.quote(text)};
          if(!owned)return result('failed','ORIGIN');
          if(blocked)return result('failed','PAGE_ATTENTION');
          if(performance.timeOrigin!==$document)return result('failed','DOCUMENT');
          if(new URL(location.href).searchParams.get('udm')!=='50')return result('failed','AI_MODE');
          const fields=Array.from(document.querySelectorAll('textarea[aria-label="Ask anything"]')).filter(visible);
          if(fields.length!==1)return result('failed','COMPOSER_COUNT');
          if(fields[0].disabled)return result('failed','COMPOSER_DISABLED');
          if(fields[0].value===expected)return result('filled');
          if(fields[0].value)return result('failed','COMPOSER_VALUE');
          const field=fields[0], setter=Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set;
          setter.call(field,expected);field.dispatchEvent(new Event('input',{bubbles:true}));
          return field.value===expected?result('filled'):result('failed','FILL_VALUE');
        })()
    """.trimIndent()
    fun submitScript(text: String, document: Double) = """
        (()=>{
          $helpers
          const result=(state,reason)=>reason?({state,document:performance.timeOrigin,reason}):({state,document:performance.timeOrigin}), expected=${JSONObject.quote(text)};
          if(!owned)return result('failed','ORIGIN');
          if(blocked)return result('failed','PAGE_ATTENTION');
          if(performance.timeOrigin!==$document)return result('failed','DOCUMENT');
          if(new URL(location.href).searchParams.get('udm')!=='50')return result('failed','AI_MODE');
          const fields=Array.from(document.querySelectorAll('textarea[aria-label="Ask anything"]')).filter(visible);
          const buttons=Array.from(document.querySelectorAll('button[data-xid="input-plate-send-button"][aria-label="Send"]')).filter(visible);
          if(fields.length!==1)return result('failed','COMPOSER_COUNT');
          if(fields[0].value!==expected)return result('failed','COMPOSER_VALUE');
          if(buttons.length===0)return result('waiting','SEND_MISSING');
          if(buttons.length!==1)return result('failed','SEND_AMBIGUOUS');
          if(buttons[0].disabled||buttons[0].getAttribute('aria-disabled')==='true')return result('waiting','SEND_DISABLED');
          buttons[0].click();return result('sent');
        })()
    """.trimIndent()
}
