package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.IOException

/** Launcher actions stage user-owned UI. A photo is attached locally and still requires Send. */
internal object HomeLauncherActions {
    const val ACTION_CAMERA = "com.plasticbuild.ripple.action.CAMERA_CHAT"
    const val ACTION_SETTINGS = "com.plasticbuild.ripple.action.SETTINGS"
    const val ACTION_CHAT = "com.plasticbuild.ripple.action.NEW_CHAT"
    const val ACTION_SNAPSHOTS = "com.plasticbuild.ripple.action.SNAPSHOTS"
    private val camera = MutableStateFlow<String?>(null)
    private val requests = LauncherDraftRequests(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    val pendingCamera = camera.asStateFlow()
    fun requestCamera(target: String) { camera.value = target }
    fun cancelPendingCamera() { camera.value = null }
    fun requestInProgress(id: String?) = requests.inProgress(id)
    fun cancelLauncherRequest(id: String? = null) {
        if (requests.cancel(id) || id == null) cancelPendingCamera()
    }
    fun beginLauncherRequest(context: Context, id: String, action: String) {
        require(action == ACTION_CAMERA || action == ACTION_CHAT)
        val app = context.applicationContext ?: context
        requests.begin(id, action, prepare = { prepareDefaultDraft(app) }, prepared = { requested, target ->
            if (requested == ACTION_CAMERA) requestCamera(target)
        }, failed = { failure ->
            android.widget.Toast.makeText(app, failure.message ?: "The new draft couldn't be opened. Try again.",
                android.widget.Toast.LENGTH_LONG).show()
        })
    }
    fun consumePendingCamera(target: String): Boolean {
        val expected = camera.value ?: return false
        if (expected != target) {
            camera.compareAndSet(expected, null)
            return false
        }
        return camera.compareAndSet(expected, null)
    }
    /** A failed save retains its original recipient. Never launch a capture into that fallback. */
    suspend fun prepareDefaultDraft(context: Context): String {
        cancelPendingCamera()
        LumoSupport.homeUrl(context)
        snapshotFlow { LumoSupport.homeLoading }.first { !it }
        val before = LumoSupport.homeUrl(context)
        if (LumoSupport.conversation(before)?.stagedAttachments?.isNotEmpty() == true)
            throw IOException("Send or remove pending attachments before starting a new camera or chat draft.")
        val provider = LocalAiPreferences.provider(context)
        LumoSupport.resetHome(context, provider)
        snapshotFlow { LumoSupport.homeLoading }.first { !it }
        val target = LumoSupport.homeUrl(context)
        if (target == before || LumoSupport.currentHomeProvider() != provider)
            throw IOException(LumoSupport.homePersistenceError ?: "The new draft couldn't be opened. Your previous chat is still available; try again.")
        return target
    }
    fun destination(intent: Intent): String? = when (intent.action) {
        ACTION_CAMERA, ACTION_CHAT -> "chat"
        ACTION_SETTINGS -> "settings"
        ACTION_SNAPSHOTS -> "snapshots"
        else -> null
    }
}
