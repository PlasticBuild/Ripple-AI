package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The canonical Lumo UI owns the transcript; this host owns only its actual Google website page. */
@Composable
internal fun GoogleWebsiteHost(broker: GoogleWebsiteBroker, modifier: Modifier = Modifier,
    onBrowserCreated: ((android.webkit.WebView) -> Unit)? = null) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val mount = remember(broker, lifecycle) { Any() }
    DisposableEffect(broker, lifecycle, mount) {
        broker.attach(mount, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) broker.resumed(mount)
            else if (event in setOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY)) broker.paused(mount)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); broker.detach(mount) }
    }
    val request = broker.pending
    var providerWait by remember(broker.state) { mutableLongStateOf(broker.state.requestPolicy.remainingMillis()) }
    LaunchedEffect(broker.state, broker.state.providerWaitRevision, lifecycleState, request) {
        do {
            providerWait = broker.state.requestPolicy.remainingMillis()
            if (request == null || !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) break
            kotlinx.coroutines.delay(if (providerWait > 0) minOf(providerWait, 1_000L) else 1_000L)
        } while (true)
    }
    if (request?.reviewHistory == true && !request.reviewed) {
        AlertDialog(onDismissRequest = { broker.clearTransient() }, title = { Text("Continue this chat with Google AI?") },
            text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Text("Google processes the text online. Continue sends exactly the visible messages below to a new Google conversation. New chat sends only your current question; older messages stay in Ripple.")
                if (request.historyError == null) SelectionContainer { Text(request.history.joinToString("\n\n") {
                    (if (it.role == "user") "You: " else "Assistant: ") + it.displayText.orEmpty()
                }) } else Text(request.historyError + "\n\nCurrent question:\n" + request.history.last().displayText.orEmpty())
            } }, confirmButton = { TextButton(enabled = request.historyError == null, onClick = { broker.review(request, true) }) { Text("Continue") } },
            dismissButton = { Row { TextButton(onClick = { broker.review(request, false) }) { Text("New chat") }; TextButton(onClick = { broker.clearTransient() }) { Text("Cancel") } } })
        return
    }
    if (request?.attention != null && !request.manualWebsite) {
        AlertDialog(onDismissRequest = { broker.clearTransient() }, title = { Text("Google needs your attention") },
            text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Text(request.photoPreparationPause?.message ?: requireNotNull(request.attention).message)
                Text("Open the same Google page to complete any verification yourself. Recheck only reads the page; it does not send your message again.")
                if (providerWait > 0) Text(if (broker.state.requestPolicy.serverRemainingMillis() > 0)
                    "Google asked Ripple to wait. Recheck is available after the wait."
                    else "Ripple is spacing its Google requests. Your draft and photo remain in this chat.")
                if (request.recheckRequested) Text("Checking the current page…")
                if (request.reviewedPageReady && !broker.canSendReviewed(request) && !broker.canResumeReviewedPhoto(request) && !request.photoResumeRequested) Text(
                    "The page is ready, but this message cannot be resent safely. Check Google's page, or cancel this attempt; your chat and photo stay in Ripple.")
                if (request.photoResumeRequested) Text("Checking the current photo composer…")
                if (broker.canResumeReviewedPhoto(request)) Text("Your photo and unsent message are still owned by this chat. Resume checks the composer again before continuing; it never uploads a supplied photo twice.")
                if (broker.canSendReviewed(request)) {
                    Text("This unsent message is held for your review:")
                    SelectionContainer { Text(request.history.last().displayText.orEmpty()) }
                }
            } }, confirmButton = {
                TextButton(onClick = { broker.openWebsiteForReview(request) }) { Text("Open Google") }
            }, dismissButton = { Row {
                if (broker.canResumeReviewedPhoto(request)) TextButton(onClick = { broker.requestPhotoResume(request) }) { Text("Resume photo message") }
                else if (broker.canSendReviewed(request)) TextButton(onClick = { broker.sendReviewed(request) }) { Text("Send held message") }
                else TextButton(enabled = providerWait <= 0 && !request.recheckRequested,
                    onClick = { broker.recheckWebsite(request) }) { Text("Recheck page") }
                TextButton(onClick = { broker.clearTransient() }) { Text("Cancel") }
            } })
    }
    if (!broker.started) return
    val state = broker.state
    val token = broker.browserToken()
    key(state, token) {
        var web by remember { mutableStateOf<android.webkit.WebView?>(null) }
        var touch by remember { mutableStateOf<((Float, Float) -> Boolean)?>(null) }
        val photoPageOwner = remember(state, token, web) { Any() }
        val scope = rememberCoroutineScope()
        var reviewingPhoto by remember(request, web) { mutableStateOf(false) }
        suspend fun reviewPhoto(owner: GoogleWebsiteBroker.Request): GoogleWebsitePhotoUpload.Review? {
            val photo = owner.photo ?: return null
            val view = web ?: return null
            val url = view.url ?: return null
            fun current() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && broker.pending === owner &&
                broker.state === state && web === view && view.url == url && BrowserPrivacy.isSessionActive(token)
            if (!current()) return null
            val first = GoogleWebsitePhotoActions.parse(awaitGoogleScript { callback ->
                view.evaluateJavascript(GoogleWebsitePhotoActions.probe(photo.upload.fileName)) { callback(it) }
            })
            delay(150)
            if (!current()) return null
            val second = GoogleWebsitePhotoActions.parse(awaitGoogleScript { callback ->
                view.evaluateJavascript(GoogleWebsitePhotoActions.probe(photo.upload.fileName)) { callback(it) }
            })
            return if (current() && first == second) photo.review(photoPageOwner, url, second) else null
        }
        LaunchedEffect(request, request?.photoResumeRequested, web, lifecycleState) {
            val owner = request ?: return@LaunchedEffect
            if (!owner.photoResumeRequested) return@LaunchedEffect
            val review = try { reviewPhoto(owner) } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            broker.resumeReviewedPhoto(state, owner, review)
        }
        val photoSession = remember(request, request?.reviewed, request?.attention, lifecycleState, photoPageOwner) {
            request?.photo?.takeIf { request.reviewed && request.attention == null && !request.uploadAcknowledged }?.let { photo ->
                GoogleWebsitePhotoSession(photo, photoPageOwner, state.requestPolicy) { broker.canUpload(photo.upload) }
            }
        }
        DisposableEffect(photoSession) { onDispose { photoSession?.close() } }
        LaunchedEffect(photoSession, web, touch) {
            val session = photoSession ?: return@LaunchedEffect
            val view = web ?: return@LaunchedEffect
            val input = touch ?: return@LaunchedEffect
            if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
            try {
                session.run(view, input)
                request?.photo?.let { broker.photoReady(it.upload) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val owner = request
                if (owner != null && broker.pending === owner && broker.state === state && web === view) {
                    val verification = if (failure is GooglePhotoFormFailure && failure.reason == GoogleWebsitePhotoActions.Reason.VERIFICATION) true
                    else if (GoogleWebsitePagePolicy.unsupportedPage(view.url) == GoogleWebsitePageFailure.VERIFICATION) true
                    else if (GoogleAiPage.googlePage(view.url)) try {
                        val url = view.url
                        val raw = awaitGoogleScript { callback -> view.evaluateJavascript(GoogleAiPage.readScript) { callback(it) } }
                        val observed = GoogleAiPage.observation(raw)
                        view.url == url && observed.state == "attention" && observed.attentionReason == "verification"
                    } catch (timeout: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (failure is GooglePhotoPreparationTimeout) false else throw timeout
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                    else false
                    if (broker.pending === owner && broker.state === state && web === view) {
                        if (verification) { state.error = GoogleWebsitePageFailure.VERIFICATION.message; broker.pageFailed(state, GoogleWebsitePageFailure.VERIFICATION) }
                        else owner.photo?.let { photo ->
                            if (failure is GooglePhotoPreparationTimeout) broker.photoPreparationTimedOut(photo.upload, failure.pause)
                            else broker.photoFailed(photo.upload, failure)
                        }
                    }
                }
            }
        }
        val manualPage = request?.manualWebsite == true
        val pageModifier = modifier.zIndex(if (manualPage) 1f else 0f).then(if (manualPage)
            Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = 1f))
                .pointerInput(Unit) { awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Native page/buttons keep the entire gesture when they own DOWN.
                    if (!down.isConsumed) {
                        down.consume()
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                } }
                .semantics { paneTitle = "Google page review" }.testTag("google-page-review") else Modifier)
        GoogleAiSearchChat(startUrl = broker.startUrl, visible = lifecycleState.isAtLeast(Lifecycle.State.RESUMED), modifier = pageModifier,
            state = state, onCreated = { web = it; onBrowserCreated?.invoke(it) }, onDisposed = { if (web === it) { web = null; touch = null } }, browserSessionId = token, hostOnly = true,
            onWebsiteObservation = { broker.observed(state, it) }, submissionEnabled = false,
            onWebsiteFailure = { broker.pageFailed(state, it) },
            websiteFileChoice = { view, params -> photoSession?.choose(view, params) },
            onWebsiteAutomationReady = { view, input -> if (web === view) touch = input },
            keepReadingInBackground = { broker.backgroundAllowed() },
            websiteManual = request?.manualWebsite == true,
            websiteObservationEnabled = broker.observationAllowed(),
            websiteAutomationHeld = request?.attention != null,
            onWebsiteReturn = { broker.pending?.let(broker::recheckWebsite) },
            onWebsiteReviewObservation = { observed, sameDocument ->
                val owner = request
                if (owner?.photo == null || state.websiteAcknowledged(owner.intentId))
                    broker.reviewedObservation(state, observed, sameDocument)
                else if (!reviewingPhoto) {
                    reviewingPhoto = true
                    scope.launch {
                        try {
                            val review = try { reviewPhoto(owner) } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { null }
                            broker.reviewedPhotoObservation(state, owner, observed, sameDocument, review)
                        } finally { reviewingPhoto = false }
                    }
                }
            })
    }
}
