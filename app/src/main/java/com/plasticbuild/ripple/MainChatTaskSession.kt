package com.plasticbuild.ripple

import android.app.Activity
import android.app.ActivityManager
import android.os.Bundle
import android.provider.Settings
import java.util.UUID

/** Task identity governs idle chats; an exact accepted background response may reattach. */
internal object MainChatTaskSession {
    private const val PREFS = "main_chat_task"
    private const val TASK = "task_id"
    private const val TOKEN = "session_token"
    private const val BOOT = "boot_count"
    internal const val STATE_TOKEN = "ripple.main_chat_task_token"

    fun enter(activity: Activity, savedState: Bundle?): String {
        val app = activity.applicationContext
        val prefs = app.getSharedPreferences(PREFS, 0)
        val previous = prefs.getString(TOKEN, null)?.takeIf(::validToken)?.let {
            MainChatTaskIdentity(prefs.getInt(TASK, -1), it, prefs.getInt(BOOT, -1))
        }
        val boot = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
        // An icon alias may create a second Activity while the original task still
        // exists. That is not evidence that the user removed the app from Recents.
        val alive = runCatching { app.getSystemService(ActivityManager::class.java).appTasks
            .mapNotNull { it.taskInfo?.taskId }.toSet() }.getOrDefault(emptySet())
        val decision = MainChatTaskPolicy.enter(previous, activity.taskId,
            savedState?.getString(STATE_TOKEN), boot, alive)
        prefs.edit().putInt(TASK, decision.identity.taskId).putString(TOKEN, decision.identity.token)
            .putInt(BOOT, decision.identity.bootCount).apply()
        // An accepted ordinary response belongs to its live conversation, not the
        // removed Activity/task. A new task may reattach it, never replay its Send.
        if (decision.fresh && !LumoSupport.hasProtectedHomeResponse(app)) LumoSupport.startFreshHomeTask(app)
        return decision.identity.token
    }

    fun finish(activity: Activity, token: String?) {
        if (!activity.isFinishing || activity.isChangingConfigurations) return
        val app = activity.applicationContext
        val prefs = app.getSharedPreferences(PREFS, 0)
        val current = prefs.getString(TOKEN, null)?.takeIf(::validToken)?.let {
            MainChatTaskIdentity(prefs.getInt(TASK, -1), it, prefs.getInt(BOOT, -1))
        }
        if (!MainChatTaskPolicy.owns(current, activity.taskId, token)) return
        // A stale Activity or an older icon-alias task cannot retire a newer owner.
        prefs.edit().clear().apply()
        LumoSupport.finishHomeTask(app)
    }

    internal fun validToken(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
}

internal data class MainChatTaskIdentity(val taskId: Int, val token: String, val bootCount: Int)
internal data class MainChatTaskDecision(val identity: MainChatTaskIdentity, val fresh: Boolean)

internal object MainChatTaskPolicy {
    fun owns(current: MainChatTaskIdentity?, taskId: Int, token: String?): Boolean =
        current != null && token != null && taskId == current.taskId && token == current.token && MainChatTaskSession.validToken(token)

    fun enter(previous: MainChatTaskIdentity?, taskId: Int, restoredToken: String?, bootCount: Int,
        liveTaskIds: Set<Int>): MainChatTaskDecision {
        val restored = restoredToken?.takeIf(MainChatTaskSession::validToken)
        val sameBoot = previous != null && (previous.bootCount < 0 || bootCount < 0 || previous.bootCount == bootCount)
        val preserved = previous != null && (
            restored == previous.token || (sameBoot && (previous.taskId == taskId || previous.taskId in liveTaskIds)))
        // Android can restore the task after reclaiming the process. Its saved token
        // also covers a preference write that had not reached disk before reclaim.
        val restoringWithoutMarker = previous == null && restored != null
        val token = if (preserved) previous!!.token else restored ?: UUID.randomUUID().toString()
        return MainChatTaskDecision(MainChatTaskIdentity(taskId, token, bootCount), !(preserved || restoringWithoutMarker))
    }
}
