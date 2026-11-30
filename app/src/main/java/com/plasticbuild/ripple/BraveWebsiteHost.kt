package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.ui.SearchBrowser

/** The real provider page stays request-owned behind Ripple's native transcript.
 * Open website reveals it and pauses automatic intake; no browser UI or private API is emulated.
 */
@Composable
internal fun BraveWebsiteHost(broker: BraveWebsiteBroker, modifier: Modifier = Modifier, owner: Any? = null) {
    if (!broker.hostedBy(owner)) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // The mount token also protects against disposal of an outgoing composition
    // after this broker's replacement host is already visible and resumed.
    val host = remember(broker, owner, lifecycle) { BraveWebsiteHostLifecycle(broker, owner, lifecycle) }
    DisposableEffect(host) {
        broker.enableOwnedTextPages()
        host.attach()
        onDispose { host.close() }
    }
    // Only the observable current mount may create a review or provider page.
    val request = host.requestForRendering ?: return
    DisposableEffect(host, request) {
        // Chat switches and real unmounts still cancel; replaced hosts cannot
        // cancel a request that the new host has taken over.
        onDispose { host.requestDisposed(request) }
    }
    if (request.prompt == null) {
        var includeHistory by remember(request) { mutableStateOf(false) }
        val preview = runCatching { broker.preview(request, includeHistory) }
        AlertDialog(onDismissRequest = { broker.cancel(request) }, title = { Text(if (broker.ghost) "Brave AI once in Ghost?" else "Send to Brave AI website?") },
            text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text("Brave searches the web on its servers. It sees this request and your IP address. Its encrypted website conversation is normally erased after 24 hours of inactivity. This is online, and Brave's policies apply.")
                if (broker.ghost) Text("Only the exact text shown below is shared, including any visible tool guidance. Original files, prior messages and other chats stay in Ripple. Ripple will not save this Ghost chat.")
                else if ((request.imageUpload == null || request.purpose == BraveWebsitePurpose.CHAT_PHOTO || request.referencePhoto) && request.history.isNotEmpty()) Row {
                    Checkbox(checked = includeHistory, onCheckedChange = { includeHistory = it })
                    Text(if (request.referencePhoto) "Share the visible prior messages shown below. Other earlier attachments are not uploaded."
                        else "Share the visible prior messages shown below. Original attachments are not uploaded.")
                }
                if (request.history.any { it.hasAttachments }) Text(if (request.referencePhoto)
                    "Only the retained user photo attached to this request is uploaded. Other earlier attachments stay in Ripple."
                    else if (request.purpose == BraveWebsitePurpose.CHAT_PHOTO)
                    "Earlier attachments are kept in Ripple. Only this message's photo is uploaded." else "Earlier attachments are kept in Ripple. This website request contains text only.")
                if (request.referencePhoto) Text("This chat's retained user photo will be uploaded as context for your question, as a re-encoded copy without location or camera details. The original file stays in Ripple.")
                else if (request.purpose == BraveWebsitePurpose.CHAT_PHOTO) Text("This message's photo will be uploaded directly to Brave AI after you confirm, as a re-encoded copy without its location or camera details. The original file stays in Ripple.")
                else if (request.imageUpload != null) Text("The area selected for this image search will be uploaded directly to Brave AI after you confirm. Prior messages and other attachments stay in Ripple.")
                Text("Exact website prompt", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                SelectionContainer { Text(preview.getOrElse { it.message ?: "This request cannot be shared." }, style = MaterialTheme.typography.bodySmall) }
                request.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(onClick = { broker.approve(request, includeHistory) }, enabled = preview.isSuccess) { Text(if (broker.ghost) "Allow once" else if (request.purpose == BraveWebsitePurpose.CHAT_PHOTO || request.referencePhoto) "Send photo and text" else if (request.imageUpload != null) "Send selected area and text" else "Send shown text") } },
            dismissButton = { TextButton(onClick = { broker.cancel(request) }) { Text("Cancel") } })
        return
    }
    // Automatic retained-photo answers never mount a legacy fallback page. The first resumed
    // host atomically admits their application-context owner, even if approval preceded this effect.
    if (request.referencePhoto && request.directTextSend) {
        BraveRetainedReferenceHost(broker, request, host, modifier)
        return
    }
    // Only an already approved ordinary GET answer owns this app-context page.
    // A new composition reuses the exact Request's page; it never resends its URL.
    if (request.ownedTextPageAttempted) {
        BraveRetainedTextHost(broker, request, host, modifier)
        return
    }
    var reader by remember(request) { mutableStateOf<BraveWebsiteDomReader?>(null) }
    var uploader by remember(request) { mutableStateOf<BraveCaptureUpload?>(null) }
    var preparer by remember(request) { mutableStateOf<BraveTextFormSubmit?>(null) }
    var nativeView by remember(request) { mutableStateOf<android.webkit.WebView?>(null) }
    val form = request.imageUpload == null && request.textDelivery == BraveTextDelivery.FORM
    fun formCurrent(view: android.webkit.WebView): Boolean = host.current && broker.current(request) &&
        nativeView === view && request.textForm.owns(view) && !request.manual && !request.automaticPaused &&
        !request.textForm.manualReadingOnly && !request.textForm.activated && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun readActivatedForm(view: android.webkit.WebView) {
        if (host.current && broker.current(request) && nativeView === view && request.textForm.canRead(view) &&
            !request.manual && !request.automaticPaused && reader == null) {
            preparer?.close(); preparer = null
            reader = BraveWebsiteDomReader(view, broker, request,
                ownsHost = { host.current && nativeView === view && request.textForm.canRead(view) },
                documentMarker = request.textForm.documentMarker)
        }
    }
    SideEffect { nativeView?.let { view ->
        view.alpha = if (request.manual) 1f else 0f
        view.importantForAccessibility = if (request.manual) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.isFocusable = request.manual; view.isFocusableInTouchMode = request.manual
        if (!request.manual) view.clearFocus()
    } }
    val hostModifier = if (request.manual) modifier.zIndex(20f).background(MaterialTheme.colorScheme.surface)
        else modifier.zIndex(-1f).alpha(0f).clearAndSetSemantics { }.pointerInput(request) {
            // Hidden provider input ends here; direct app-owned automation still targets the native view.
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    Column(hostModifier) {
        if (request.manual) Row(Modifier.fillMaxWidth()) {
            Text("Automatic reading paused", Modifier.weight(1f).padding(12.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { broker.returnToChat(request) }) { Text("Back to Ripple") }
        }
        SearchBrowser(if (request.imageUpload != null || form) AskBraveBrowser.LANDING_URL else AskBraveBrowser.textUrl(requireNotNull(request.prompt)), AskBraveBrowser.NAME, true,
            Modifier.weight(1f).fillMaxWidth(),
            onCreated = { view ->
                nativeView = view
                view.setOnTouchListener { _, _ -> !request.manual }
                view.isFocusable = request.manual; view.isFocusableInTouchMode = request.manual
                if (!request.manual) view.clearFocus()
                view.importantForAccessibility = if (request.manual) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                view.alpha = if (request.manual) 1f else 0f
                if (form) {
                    if (!request.textForm.bind(view)) broker.fail(request, "Brave AI's request page was replaced. Retry explicitly; nothing was resent.")
                } else if (request.imageUpload == null) reader = BraveWebsiteDomReader(view, broker, request, ownsHost = { host.current })
            }, onDisposed = { view -> if (nativeView === view) { host.pageDisposed(request); reader?.close(); reader = null; uploader?.close(); uploader = null; preparer?.close(); preparer = null; nativeView = null } },
            // An invisible reading page must not swallow Back; only the opened website returns to Ripple.
            onReturn = if (request.manual) ({ broker.returnToChat(request) }) else null, chatSessionId = request.sessionId, clearChrome = true, allowFileUploads = false, webInteractionEnabled = request.manual,
            automaticFileChoice = if (request.imageUpload != null) ({ view, params -> uploader?.choose(view, params) }) else null,
            // Reloading a provider page could replay a request. This local opt-out never changes user preferences.
            allowAutomaticPageRetry = false,
            // Only this host opts in, and only for a read that qualifies for background continuation.
            keepRunningWhilePaused = { host.current && broker.backgroundEligible(request) },
            onAutomationReady = if (request.imageUpload != null) ({ view, touch ->
                uploader = BraveCaptureUpload(view, requireNotNull(request.imageUpload), requireNotNull(request.prompt),
                    current = { host.current && broker.current(request) && !request.manual && !request.automaticPaused },
                    touch = { x, y ->
                        view.setOnTouchListener(null)
                        try { touch(x, y) } finally { view.setOnTouchListener { _, _ -> !request.manual } }
                    }, submitted = { if (host.current) broker.imageSubmitted(request) }, attention = { if (host.current) broker.attention(request, it) })
            }) else if (form) ({ view, _ ->
                if (formCurrent(view) && preparer == null && reader == null) {
                    if (request.textForm.fillClaimed) broker.attention(request, "This Brave AI request cannot restart automatically. Open its page; nothing was resent.")
                    else preparer = BraveTextFormSubmit(view, requireNotNull(request.prompt), request.textForm,
                        current = { formCurrent(view) }, activated = { readActivatedForm(view) },
                        attention = { message -> if (host.current && broker.current(request) && !request.manual) broker.attention(request, message) })
                }
            }) else null)
    }
    LaunchedEffect(request.imageSubmitted, nativeView) {
        if (host.current && request.imageSubmitted && reader == null) nativeView?.let { reader = BraveWebsiteDomReader(it, broker, request, ownsHost = { host.current }) }
    }
    LaunchedEffect(form, request.manual, request.automaticPaused, nativeView) {
        if (form && (request.manual || request.automaticPaused || request.textForm.manualReadingOnly)) {
            preparer?.close(); preparer = null
        }
    }
    DisposableEffect(request) { onDispose { reader?.close(); uploader?.close(); preparer?.close() } }
}

@Composable
private fun BraveRetainedTextHost(broker: BraveWebsiteBroker, request: BraveWebsiteBroker.Request,
    host: BraveWebsiteHostLifecycle, modifier: Modifier) {
    val page = request.ownedTextPage ?: return
    val mount = remember(host, request) { Any() }
    DisposableEffect(page, mount) { onDispose { page.detach(mount) } }
    BackHandler(request.manual) { broker.returnToChat(request) }
    val hosted = if (request.manual) modifier.zIndex(20f).background(MaterialTheme.colorScheme.surface)
        else modifier.zIndex(-1f).alpha(0f).clearAndSetSemantics { }.pointerInput(request) {
            awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
        }
    Column(hosted) {
        if (request.manual) Row(Modifier.fillMaxWidth()) {
            Text("Automatic reading paused", Modifier.weight(1f).padding(12.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { broker.returnToChat(request) }) { Text("Back to Ripple") }
        }
        AndroidView(factory = { page.attach(mount) }, modifier = Modifier.fillMaxWidth().weight(1f), update = { view ->
            view.alpha = if (request.manual) 1f else 0f
            view.isFocusable = request.manual; view.isFocusableInTouchMode = request.manual
            view.importantForAccessibility = if (request.manual) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            view.setOnTouchListener { _, _ -> !request.manual }
            if (!request.manual) view.clearFocus()
        })
    }
}

/** Reuses the SAME request-owned photo WebView on return; no factory here creates a browser. */
@Composable
private fun BraveRetainedReferenceHost(broker: BraveWebsiteBroker, request: BraveWebsiteBroker.Request,
    host: BraveWebsiteHostLifecycle, modifier: Modifier) {
    val epoch = host.resumeEpoch
    val hostToken = host.mountToken
    val page = request.ownedReferencePage ?: return
    val windowSize = LocalWindowInfo.current.containerSize
    val mount = remember(host, request, epoch) { Any() }
    DisposableEffect(page, mount) { onDispose { page.detach(mount) } }
    BackHandler(request.manual) { broker.returnToChat(request) }
    val hosted = if (request.manual) modifier.zIndex(20f).background(MaterialTheme.colorScheme.surface)
        else modifier.zIndex(-1f).alpha(0f).clearAndSetSemantics { }.pointerInput(request) {
            awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
        }
    Column(hosted) {
        if (request.manual) Row(Modifier.fillMaxWidth()) {
            Text("Automatic reading paused", Modifier.weight(1f).padding(12.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { broker.returnToChat(request) }) { Text("Back to Ripple") }
        }
        // Retention detaches the old Activity's parent on pause. Resume remounts the exact view,
        // with an opaque new UI owner; outgoing disposal cannot detach its replacement.
        key(epoch) {
            AndroidView(factory = { context ->
                page.attach(mount, hostToken) { host.foreground && host.resumeEpoch == epoch }?.let { nativePage ->
                    BraveReferencePhotoViewport(context, nativePage,
                        initialAutomatic = !request.manual && !request.automaticPaused)
                } ?: View(context)
            }, modifier = Modifier.fillMaxWidth().weight(1f), update = { container ->
                if (container is BraveReferencePhotoViewport && container.page.parent === container) {
                    container.updateViewport(windowSize.width, windowSize.height,
                        automatic = !request.manual && !request.automaticPaused)
                    val view = container.page
                    view.alpha = if (request.manual) 1f else 0f
                    view.isFocusable = request.manual; view.isFocusableInTouchMode = request.manual
                    view.importantForAccessibility = if (request.manual) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    view.setOnTouchListener { _, _ -> !request.manual }
                    if (!request.manual) view.clearFocus()
                    page.foregroundReading()
                }
            })
        }
    }
}

/** Native gear menu only; keeps challenge recovery out of the transcript. */
@Composable
internal fun BraveWebsiteMenuItems(broker: BraveWebsiteBroker, onDismiss: () -> Unit) {
    broker.pending?.takeIf { it.prompt != null }?.let { request ->
        DropdownMenuItem(text = { Text("Open Brave AI website") }, onClick = { onDismiss(); broker.openWebsite(request) })
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    DropdownMenuItem(text = { Column {
        Text("Review next Brave message")
        Text("Preview it before sending, with an option to share earlier text", style = MaterialTheme.typography.bodySmall)
    } }, onClick = {
        onDismiss()
        broker.reviewNextSend()
        android.widget.Toast.makeText(context, "Your next Brave message will show a review before it is sent.",
            android.widget.Toast.LENGTH_LONG).show()
    })
}

@Composable
internal fun BraveWebsiteControls(broker: BraveWebsiteBroker,
    fillDraft: (String) -> Unit, canUseProposal: (BraveToolRequest) -> Boolean) {
    broker.pending?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    broker.toolProposal?.let { proposal ->
        var review by remember(proposal) { mutableStateOf(false) }
        TextButton(onClick = { review = true }) { Text("Review proposed ${proposal.name.key} operation") }
        if (review) AlertDialog(onDismissRequest = { review = false }, title = { Text("Review Ripple tool request") },
            text = { Column { Text(proposal.request); Text("This came from website content. Nothing has run. Review the command in the composer and press Send to authorize Ripple's normal local tool pipeline.", style = MaterialTheme.typography.bodySmall)
                if (!canUseProposal(proposal)) Text("This operation is unsupported, disabled, or missing the required files. No tool will run.", color = MaterialTheme.colorScheme.error) } },
            confirmButton = { TextButton(onClick = { if (canUseProposal(proposal)) { fillDraft(proposal.request); broker.clearProposal(proposal); review = false } }, enabled = canUseProposal(proposal)) { Text("Review in composer") } },
            dismissButton = { TextButton(onClick = { broker.clearProposal(proposal); review = false }) { Text("Dismiss") } })
    }
}
