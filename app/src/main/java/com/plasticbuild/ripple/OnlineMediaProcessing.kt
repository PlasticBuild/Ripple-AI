package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** One request's choice is shared by its online primary, helper and final answer. */
internal class OnlineMediaRequest(
    private val context: Context,
    private var choice: OnlineMediaMode? = null,
    private val authorize: (suspend () -> OnlineMediaMode?)? = null,
) {
    private var ghostPhotosApproved = false
    suspend fun resolve(history: List<LumoMessage>): OnlineMediaMode = resolveForPhotos(OnlineMediaProcessing.hasPhotos(history))
    suspend fun resolvePhotos(): OnlineMediaMode = resolveForPhotos(true)
    private suspend fun resolveForPhotos(photos: Boolean): OnlineMediaMode {
        if (GhostOnlinePolicy.active()) {
            if (photos && !ghostPhotosApproved) {
                if (authorize?.invoke() != OnlineMediaMode.LOCAL_DESCRIPTION)
                    throw IOException("Ghost photo assistance was not approved. Original photos were not sent online.")
                currentCoroutineContext().ensureActive()
                ghostPhotosApproved = true
            }
            return OnlineMediaMode.LOCAL_DESCRIPTION
        }
        return choice ?: if (photos && OnlineMediaSettings.askEveryTime(context)) {
            val approved = authorize?.invoke()
                ?: throw IOException("Photo sharing was cancelled. Nothing was sent online. Choose how to share photos and send again.")
            currentCoroutineContext().ensureActive()
            choice = approved
            approved
        } else OnlineMediaSettings.mode(context).also { if (photos) choice = it }
    }
    suspend fun prepare(history: List<LumoMessage>, systemPrompt: String): SnapshotContextInput {
        return OnlineMediaProcessing.prepare(context, history, systemPrompt, resolve(history))
    }
}

internal object OnlineMediaProcessing {
    fun hasPhotos(history: List<LumoMessage>) = modelInputHistory(history).any { message -> message.attachments.any { it.images.isNotEmpty() } }
    fun helpPolicy(context: Context, primaryIsLocal: Boolean, mode: OnlineMediaMode?, history: List<LumoMessage>): OnlineMediaHelpPolicy {
        val needsDescription = modelInputHistory(history).any { it.attachments.isNotEmpty() } &&
            (mode ?: OnlineMediaSettings.mode(context)) == OnlineMediaMode.LOCAL_DESCRIPTION
        val localHelper = AssistantHelpSettings.localEnabled(context) || needsDescription
        return OnlineMediaHelpPolicy(localHelper, primaryIsLocal || localHelper)
    }

    /** Changes only the outbound copy. Local inference and saved/displayed photos remain intact. */
    suspend fun prepare(context: Context, history: List<LumoMessage>, systemPrompt: String, mode: OnlineMediaMode,
        describe: suspend (List<LumoMessage>, String) -> SnapshotContextInput = { messages, prompt ->
            PrivacyProcessing.prepare(context, messages, prompt, forceLocal = true)
        }): SnapshotContextInput {
        val modelHistory = modelInputHistory(history)
        if (modelHistory.none { it.attachments.isNotEmpty() }) return SnapshotContextInput(modelHistory, systemPrompt)
        if (mode == OnlineMediaMode.LOCAL_DESCRIPTION || GhostOnlinePolicy.active()) return describe(modelHistory, systemPrompt).also { result ->
            currentCoroutineContext().ensureActive()
            if (result.history.any { it.attachments.isNotEmpty() })
                throw IOException(if (GhostOnlinePolicy.active())
                    "Ghost photo assistance requires a local AI description. Original photos were not sent online."
                    else "Local description preparation did not remove the original attachments. Nothing was sent online.")
        }
        return withContext(Dispatchers.IO) {
            SnapshotContextInput(modelHistory.map { message -> message.copy(attachments = message.attachments.map { attachment ->
                attachment.copy(images = attachment.images.map { image ->
                    currentCoroutineContext().ensureActive()
                    PhotoUploadPrivacy.prepareUpload(image)
                })
            }) }, systemPrompt)
        }
    }
}

internal data class OnlineMediaHelpPolicy(val allowLocalHelper: Boolean, val requiresLocalRuntime: Boolean)
