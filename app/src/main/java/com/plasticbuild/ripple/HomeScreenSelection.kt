package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.snapshotFlow
import com.plasticbuild.ripple.RippleAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** A temporary, explicit screen attachment. Nothing leaves the device until Send. */
object HomeScreenSelection {
    const val EXTRA_HOME_LUMO = "HOME_LUMO_SELECTION"
    internal const val EXTRA_REQUEST = "HOME_SCREEN_REQUEST"
    private data class Pending(val ticket: ScreenSelectionTicket, val conversation: LumoConversation, var stage: Job? = null) {
        @Volatile var attachment: LumoAttachment? = null
    }
    private var pending: Pending? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private val completion = MutableStateFlow<String?>(null)
    internal val completedTarget = completion.asStateFlow()

    @JvmStatic fun start(context: Context): Boolean {
        android.util.Log.i("HomeScreenSelection", "Screen selection requested")
        val app = context.applicationContext ?: context
        val target = LumoSupport.homeUrl(app)
        if (LumoSupport.homeLoading) return message(context, "Your conversation is still opening. Try again in a moment.")
        val conversation = LumoSupport.conversation(target)
            ?: return message(context, "Your conversation is unavailable. Reopen the chat and select a screen area again.")
        if (conversation.busy) return message(context, "Wait for the response to finish, then select a screen area.")
        val service = RippleAccessibilityService.instance
        if (service == null || Build.VERSION.SDK_INT < 30)
            return message(context, "Enable the accessibility service to capture a screen area.")
        if (!providerAvailable(conversation.provider.key)) return message(context, "This assistant is unavailable. Choose another assistant first.")
        pending?.ticket?.let { cancel(it.id) }
        val request = Pending(ScreenSelectionTicket(target, conversation.provider.key), conversation)
        pending = request
        if (!service.showHomeSelection(request.ticket)) { cancel(request.ticket.id); return message(context, "The capture button couldn't be shown. Try again.") }
        android.util.Log.i("HomeScreenSelection", "Temporary capture control shown")
        watcher = scope.launch(start = CoroutineStart.LAZY) {
            combine(snapshotFlow { !LumoSupport.homeLoading && LumoSupport.isHomeConversation(target) && LumoSupport.conversation(target) === conversation },
                ProviderRegistry.records) { sameChat, providers -> sameChat && providers.any { it.id == conversation.provider.key && it.enabled } }
                .collect { available -> if (!available) {
                    android.util.Log.i("HomeScreenSelection", "Screen selection canceled because its destination changed")
                    cancel(request.ticket.id)
                } }
        }
        watcher?.start()
        Toast.makeText(context, "Open the screen you want, then tap Capture. Drag the button to move it; X cancels.", Toast.LENGTH_LONG).show()
        // Deliberately do not move tasks, launch Home, capture, or open another app.
        return true
    }

    private fun providerAvailable(provider: String) = ProviderRegistry.records.value.any { it.id == provider && it.enabled }
    internal fun valid(ticket: ScreenSelectionTicket): Boolean {
        val current = pending ?: return false
        return current.ticket === ticket && ticket.active && !LumoSupport.homeLoading && LumoSupport.isHomeConversation(ticket.target) &&
            LumoSupport.conversation(ticket.target) === current.conversation && current.conversation.provider.key == ticket.provider && providerAvailable(ticket.provider)
    }
    internal fun beginCapture(context: Context, ticket: ScreenSelectionTicket): Boolean {
        if (!valid(ticket)) { cancel(ticket.id); return message(context, "That conversation changed. Select a screen area again from your current chat.") }
        if (pending?.conversation?.busy == true) return message(context, "Wait for the response to finish, then tap Capture.")
        return ticket.beginCapture()
    }
    internal fun canCapture(ticketId: String?, target: String?): Boolean = pending?.ticket?.let {
        it.id == ticketId && it.target == target && it.capturing && valid(it)
    } == true
    /** Read on the main thread before captured() advances the ticket. Null rejects stale captures. */
    internal fun captureRetention(ticketId: String?, target: String?): Boolean? {
        if (!canCapture(ticketId, target)) return null
        return pending?.conversation?.let { !it.ghost }
    }
    internal fun captured(ticketId: String?, target: String?): Boolean {
        val ticket = pending?.ticket ?: return false
        return canCapture(ticketId, target) && ticket.captured()
    }
    internal fun target(intent: Intent): String? {
        val ticket = pending?.ticket ?: return null
        return ticket.target.takeIf { ticket.accepts(intent) && valid(ticket) }
    }
    internal fun cancelSelection(target: String?) { pending?.ticket?.takeIf { it.target == target }?.let {
        android.util.Log.i("HomeScreenSelection", "Selection closed without adding a crop")
        cancel(it.id)
    } }
    internal fun cancel(ticketId: String, keepAttachment: Boolean = false) {
        val current = pending?.takeIf { it.ticket.id == ticketId } ?: return
        pending = null; current.ticket.cancel(); watcher?.cancel(); watcher = null
        current.stage?.cancel(); completion.value = null
        if (!keepAttachment) current.attachment?.let(current.conversation::removeStagedAttachment)
        RippleAccessibilityService.instance?.dismissHomeSelection(ticketId)
    }
    internal fun serviceStopped() { pending?.ticket?.let { cancel(it.id) } }

    internal fun stageSelection(context: Context, target: String, bitmap: Bitmap, ownsBitmap: Boolean,
        prepare: suspend (Bitmap) -> LumoAttachment = { LumoAttachments.fromBitmap(it, "Screen selection") }): Boolean {
        val app = context.applicationContext ?: context
        val request = pending?.takeIf { it.ticket.target == target && it.ticket.selecting && valid(it.ticket) }
        if (request == null || request.stage?.isActive == true || completion.value != null) {
            if (ownsBitmap && !bitmap.isRecycled) bitmap.recycle()
            return if (request == null) message(app,"That conversation changed. The image was not attached.") else false
        }
        // The service ticket owns decoding, not a composition or Activity. The
        // captured repository bitmap is immutable and never recycled by this job.
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                android.util.Log.i("HomeScreenSelection", "Preparing selected crop")
                val staged = request.conversation.stageAttachment(accept = { valid(request.ticket) }) {
                    prepare(bitmap).also { request.attachment=it }
                }
                ensureActive()
                if (!staged) { message(app, request.conversation.error ?: "The image was not attached. Select the area again."); return@launch }
                if (valid(request.ticket)) {
                    android.util.Log.i("HomeScreenSelection", "Crop staged; ready to return to its conversation")
                    completion.value = target
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message(app,"The selected image couldn't be prepared. Try again.") }
            finally { if (ownsBitmap && !bitmap.isRecycled) bitmap.recycle() }
        }
        request.stage = work
        work.start()
        return true
    }
    internal fun consumeCompleted(target: String): Boolean {
        val request = pending?.takeIf { completion.value == target && it.ticket.target == target && valid(it.ticket) } ?: return false
        cancel(request.ticket.id,keepAttachment=true)
        return true
    }
    private fun message(context: Context, text: String): Boolean {
        // These are fixed UI status strings, never chat/image content or identifiers.
        android.util.Log.i("HomeScreenSelection", text)
        Toast.makeText(context, text, Toast.LENGTH_LONG).show(); return false
    }
}

/** Process-local ticket: stale callbacks cannot revive a canceled/replaced selection. */
internal class ScreenSelectionTicket(val target: String, val provider: String, val id: String = UUID.randomUUID().toString()) {
    private var phase = 0 // waiting, capturing, selecting, canceled
    val active get() = phase < 3
    val capturing get() = phase == 1
    val selecting get() = phase == 2
    fun accepts(intent: Intent): Boolean = selecting && id == intent.getStringExtra(HomeScreenSelection.EXTRA_REQUEST) &&
        target == intent.getStringExtra(HomeScreenSelection.EXTRA_HOME_LUMO)
    fun beginCapture(): Boolean { if (phase != 0) return false; phase = 1; return true }
    fun captured(): Boolean { if (phase != 1) return false; phase = 2; return true }
    fun cancel() { phase = 3 }
}
