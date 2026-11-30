package com.plasticbuild.ripple

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.IOException

internal data class ChatAttachmentState(val busy: Boolean = false, val error: String? = null)

/** Decoding belongs to the conversation, not the Activity displaying its composer. */
internal object ChatAttachmentOperations {
    private val operations = RetainedChatAttachments()
    val state get() = operations.state
    fun start(context: Context, target: String?, home: Boolean, uri: Uri, camera: Boolean) =
        operations.start(context, target, home, uri, camera)
    fun clearError(target: String) = operations.clearError(target)
    fun cancelTarget(target: String) = operations.cancelTarget(target)
    fun cancelConversation(conversation: LumoConversation) = operations.cancelConversation(conversation)
}

internal class RetainedChatAttachments(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val resolveTarget: suspend (Context, String, Boolean) -> LumoConversation = { context, target, home ->
        if (home) snapshotFlow { LumoSupport.homeLoading }.first { !it }
        if (home && !LumoSupport.isHomeConversation(target)) throw IOException("That conversation is no longer open. Attach the file again in your current chat.")
        val conversation = LumoSupport.conversation(target) ?: throw IOException("That conversation is no longer open. Attach the file again.")
        if (ProviderRegistry.resolve(context, conversation.provider.key) == null) throw IOException("This assistant was removed. Choose another assistant before attaching a file.")
        conversation
    },
    private val prepare: suspend (Context, Uri, Boolean) -> LumoAttachment = { context, uri, camera ->
        if (!camera) LumoAttachments.read(context, uri)
        else {
            val bitmap = AssistantCamera.read(context, uri)
            try { LumoAttachments.fromBitmap(bitmap, "Photo") } finally { bitmap.recycle() }
        }
    },
    private val cleanupCamera: (Context, Uri) -> Unit = AssistantCamera::delete,
    private val finishTarget: (Context, String) -> Unit = LumoSupport::finishHomeAttachment,
    private val providers: StateFlow<List<ProviderRecord>> = ProviderRegistry.records,
) {
    private class Work(val uri: Uri, val camera: Boolean) {
        lateinit var job: Job
        var owner: LumoConversation? = null
        var cancellationMessage: String? = null
    }
    private val jobs = linkedMapOf<String, Work>()
    private val mutableState = MutableStateFlow<Map<String, ChatAttachmentState>>(emptyMap())
    val state = mutableState.asStateFlow()

    fun start(context: Context, target: String?, home: Boolean, uri: Uri, camera: Boolean) {
        val app = context.applicationContext ?: context
        if (target == null) { if (camera) cleanupCamera(app, uri); return }
        val existing = jobs[target]
        if (existing != null) {
            // A duplicate activity result must not delete the file already being read.
            if (camera && (existing.uri != uri || !existing.camera)) cleanupCamera(app, uri)
            return
        }
        if (jobs.size >= 2) {
            if (camera) cleanupCamera(app, uri)
            if (home) finishTarget(app, target)
            publish(target, ChatAttachmentState(error = "Wait for the other attachments to finish, then try again."))
            return
        }
        val work = Work(uri, camera)
        work.job = scope.launch(start = CoroutineStart.LAZY) {
            var failure: String? = null
            var providerWatch: Job? = null
            try {
                val conversation = resolveTarget(app, target, home)
                ensureActive(); work.owner = conversation
                providerWatch = launch {
                    providers.collect { available ->
                        if (available.none { it.id == conversation.provider.key && it.enabled }) {
                            work.cancellationMessage = "This assistant was removed. The attachment was not added."
                            work.job.cancel()
                        }
                    }
                }
                ensureActive()
                if (!conversation.stageAttachment { prepare(app, uri, camera) })
                    failure = conversation.error ?: "This conversation changed or is busy. Attach the file again."
            } catch (cancelled: CancellationException) { failure = work.cancellationMessage; throw cancelled }
            catch (error: Exception) { failure = error.message ?: "The attachment couldn't be prepared." }
            catch (_: OutOfMemoryError) { failure = "Not enough memory for this attachment. Try a smaller file." }
            finally {
                providerWatch?.cancel()
                if (camera) cleanupCamera(app, uri)
                if (home) finishTarget(app, target)
                if (jobs[target] === work) { jobs.remove(target); publish(target, ChatAttachmentState(error = failure)) }
            }
        }
        jobs[target] = work
        publish(target, ChatAttachmentState(busy = true))
        work.job.start()
    }

    // The target is owned before the suspending recipient lookup has resolved.
    fun cancelTarget(target: String) { jobs[target]?.job?.cancel() }

    fun cancelConversation(conversation: LumoConversation) {
        jobs.values.filter { it.owner === conversation }.forEach { it.job.cancel() }
    }
    fun clearError(target: String) { if (target !in jobs) publish(target, ChatAttachmentState()) }
    internal fun cancelAll() { jobs.values.toList().forEach { it.job.cancel() } }
    private fun publish(target: String, state: ChatAttachmentState) {
        val updated = mutableState.value.toMutableMap()
        if (state.busy || state.error != null) updated[target] = state else updated.remove(target)
        while (updated.size > 8) {
            val old = updated.keys.firstOrNull { it !in jobs && it != target } ?: break
            updated.remove(old)
        }
        mutableState.value = updated
    }
}
