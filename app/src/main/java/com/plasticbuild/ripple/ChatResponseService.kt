package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class BackgroundResponseExit(message: String) : CancellationException(message) {
    companion object {
        fun reason(failure: Throwable): BackgroundResponseExit? {
            var cause: Throwable? = failure
            repeat(8) {
                val current = cause ?: return null
                if (current is BackgroundResponseExit) return current
                cause = current.cause?.takeUnless { it === current }
            }
            return null
        }
    }
}

/** Captured by one foreground Send. Visibility can pause its budget, never revive expiry. */
internal class BackgroundResponsePermit(private val stillActive: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BackgroundResponsePermit>
    fun active() = stillActive()
}

internal object BackgroundResponseWork {
    const val LIMIT_MILLIS = 150_000L
    private const val STARTUP_MILLIS = 5_000L
    private val handler = Handler(Looper.getMainLooper())
    private class Work(val job: Job, val conversation: LocalInferenceConversationOwner?) {
        val lease = BackgroundResponseLease(LIMIT_MILLIS)
        lateinit var expiry: Runnable
    }
    private val sessions = BackgroundResponseSessions<Work>()
    private var application: Application? = null
    private var visibility = LocalActivityVisibility()
    @Volatile private var visible = false
    @Volatile private var protectionEpoch = 0L
    private var startup: Runnable? = null

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            visibility.start(activity)
            returnedToHost()
        }
        override fun onActivityStopped(activity: Activity) {
            if (visibility.stop(activity, activity.isChangingConfigurations)) leavingHost()
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) { returnedToHost() }
        override fun onActivityPaused(activity: Activity) {
            // Start the handoff while the last Activity is still STARTED. Waiting for
            // ON_STOP can lose Android's visible-app foreground-service start allowance.
            // This protects only an already accepted response, never a new background send.
            if (!activity.isChangingConfigurations && visibility.only(activity)) leavingHost()
        }
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private fun returnedToHost() {
        if (visible) return
        visible = true
        protectionEpoch++
        startup?.let(handler::removeCallbacks); startup = null
        val now = SystemClock.elapsedRealtime()
        sessions.snapshot().forEach { (id, entry) ->
            handler.removeCallbacks(entry.expiry)
            if (!entry.lease.foreground(now)) expire(id, entry)
        }
        // Detach before retiring: a queued old onDestroy cannot revoke returned foreground work.
        sessions.detach()
        ChatResponseService.requestForegroundStop(protectionEpoch)
    }

    private fun leavingHost() {
        if (!visible) return
        visible = false
        protectionEpoch++
        protectExisting()
    }

    /** Register from Application.onCreate, before any Activity starts. Never in inference processes. */
    fun initialize(app: Application) {
        if (application === app) return
        application?.unregisterActivityLifecycleCallbacks(lifecycle)
        application = app
        visibility = LocalActivityVisibility()
        visible = false
        protectionEpoch++
        app.registerActivityLifecycleCallbacks(lifecycle)
    }

    fun active(id: String): Boolean = sessions.value(id)?.let {
        it.job.isActive && it.lease.active(SystemClock.elapsedRealtime())
    } == true
    fun hasWork() = sessions.hasWork()
    /** Exact live accepted ownership only; neither a restored task nor a busy flag grants this. */
    internal fun activeFor(conversation: LocalInferenceConversationOwner): Boolean = sessions.snapshot().any { (_, entry) ->
        entry.conversation === conversation && entry.job.isActive && entry.lease.active(SystemClock.elapsedRealtime())
    }
    internal fun canProtect(epoch: Long) = !visible && epoch == protectionEpoch && hasWork()
    internal fun returnedToForeground(epoch: Long) = visible && epoch == protectionEpoch
    internal fun currentProtection(): Long? = protectionEpoch.takeIf(::canProtect)
    internal fun ready(epoch: Long): Long? {
        if (!canProtect(epoch)) return null
        startup?.let(handler::removeCallbacks); startup = null
        return sessions.activate().first
    }
    fun retireIfIdle(owner: Long) = sessions.retireIfIdle(owner)
    fun end(owner: Long, reason: String = "Background service ended") { cancel(sessions.end(owner), reason) }
    private fun cancel(owners: List<Work>, reason: String) {
        owners.forEach {
            handler.removeCallbacks(it.expiry)
            it.lease.revoke()
            it.job.cancel(BackgroundResponseExit(reason))
        }
    }
    fun cancelAll(reason: String) {
        startup?.let(handler::removeCallbacks); startup = null
        cancel(sessions.clear(), reason)
        ChatResponseService.requestIdleStop()
    }

    private fun expire(id: String, entry: Work) {
        if (sessions.value(id) !== entry) return
        sessions.remove(id)
        cancel(listOf(entry), "Background response time limit reached")
        ChatResponseService.requestIdleStop()
    }

    private fun protectExisting() {
        val app = application ?: return
        val epoch = protectionEpoch
        val now = SystemClock.elapsedRealtime()
        sessions.snapshot().forEach { (id, entry) ->
            val remaining = entry.lease.background(now)
            if (remaining == null) expire(id, entry)
            else {
                handler.removeCallbacks(entry.expiry)
                handler.postDelayed(entry.expiry, remaining)
            }
        }
        if (!canProtect(epoch)) return
        // The already-admitted permit stays valid during this bounded startup, including ON_PAUSE.
        val check = Runnable {
            if (canProtect(epoch)) cancelAll("Background completion didn't start. Retry with Ripple open.")
        }
        startup?.let(handler::removeCallbacks)
        startup = check
        handler.postDelayed(check, STARTUP_MILLIS)
        try { ContextCompat.startForegroundService(app, ChatResponseService.protectionIntent(app, epoch)) }
        catch (_: Exception) { if (canProtect(epoch)) cancelAll("Background completion couldn't start. Retry with Ripple open.") }
    }

    suspend fun <T> run(context: Context, block: suspend () -> T): T {
        if (!BackgroundResponseSettings.enabled(context)) return block()
        // Workspace content contexts keep themselves as applicationContext; only
        // lifecycle registration needs the underlying Application.
        val app = WorkspaceStore.base(context) as? Application
            ?: throw IOException("Open Ripple before starting this response.")
        return coroutineScope {
            val id = UUID.randomUUID().toString()
            val entry = Work(currentCoroutineContext()[Job]!!, currentCoroutineContext()[LocalInferenceConversationOwner])
            entry.expiry = Runnable { if (!entry.lease.active(SystemClock.elapsedRealtime())) expire(id, entry) }
            withContext(Dispatchers.Main.immediate) {
                initialize(app)
                // Background protection continues existing work; it never admits a new response.
                if (!visible) throw IOException("Open Ripple before starting this response.")
                sessions.add(id, entry)
            }
            try {
                withContext(BackgroundResponsePermit { active(id) }) { block() }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    handler.removeCallbacks(entry.expiry)
                    entry.lease.revoke()
                    sessions.remove(id)
                    if (!hasWork()) { startup?.let(handler::removeCallbacks); startup = null }
                    ChatResponseService.requestIdleStop()
                }
            }
        }
    }
}

/** Protect only an existing response after the last active Ripple host pauses. */
class ChatResponseService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var session: Long? = null
    private var protectionEpoch: Long? = null
    private var protectionStartId = 0
    private var retiring = false
    private var restartRequested = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); current = this }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService command satisfies promotion even if it became stale or empty.
        val promoted = intent?.action == STOP || runCatching { promoteToForeground() }.isSuccess
        if (intent?.action == STOP || !BackgroundResponseSettings.enabled(this)) {
            BackgroundResponseWork.cancelAll("Response stopped")
            retire()
            return START_NOT_STICKY
        }
        val requested = intent?.getLongExtra(EPOCH, -1L) ?: -1L
        if (!BackgroundResponseWork.canProtect(requested)) {
            // A delayed old command must not retire protection already adopted by a newer start.
            if (retiring || session == null || protectionEpoch?.let(BackgroundResponseWork::canProtect) != true) retire()
            return START_NOT_STICKY
        }
        if (retiring) {
            restartRequested = true
            stopSelf(startId)
            return START_NOT_STICKY
        }
        protectionEpoch = requested
        protectionStartId = startId
        try {
            if (!promoted) throw IOException("Foreground start was refused")
            session = BackgroundResponseWork.ready(requested) ?: run { retire(); return START_NOT_STICKY }
            if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ripple:reply")
                .apply { setReferenceCounted(false); acquire(BackgroundResponseWork.LIMIT_MILLIS) }
        } catch (_: Exception) { finishWork("Android could not protect this background response") }
        return START_NOT_STICKY
    }
    private fun promoteToForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Replies in progress", NotificationManager.IMPORTANCE_LOW)
            .apply { description = "Visible while an opted-in response finishes in the background"; setSound(null, null) })
        val stop = PendingIntent.getService(this, 0, Intent(this, ChatResponseService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val notice = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Ripple is finishing a reply").setContentText("Background completion is on · Stop cancels the response")
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .apply { launch?.let(::setContentIntent) }.build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        else startForeground(NOTICE, notice)
    }
    override fun onTimeout(startId: Int) {
        if (startId == protectionStartId) finishWork("Android background response time limit reached")
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (startId == protectionStartId) finishWork("Android background response time limit reached")
    }
    private fun finishWork(reason: String) {
        if (retiring) return
        protectionEpoch?.takeIf(BackgroundResponseWork::canProtect)?.let {
            session?.let { owner -> BackgroundResponseWork.end(owner, reason) }
                ?: BackgroundResponseWork.cancelAll(reason)
        }
        retire()
    }
    private fun retire() {
        retiring = true
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    private fun stopIfIdle() {
        val owner = session
        if (owner == null && !BackgroundResponseWork.hasWork() || owner != null && BackgroundResponseWork.retireIfIdle(owner)) retire()
    }
    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        session?.let { BackgroundResponseWork.end(it) }
        if (current === this) current = null
        super.onDestroy()
        if (restartRequested && BackgroundResponseSettings.enabled(this)) {
            BackgroundResponseWork.currentProtection()?.let { epoch ->
                runCatching { ContextCompat.startForegroundService(this, protectionIntent(this, epoch)) }
                    .onFailure { if (BackgroundResponseWork.canProtect(epoch)) BackgroundResponseWork.cancelAll("Background completion could not restart") }
            }
        }
    }
    companion object {
        @Volatile private var current: ChatResponseService? = null
        internal fun protectionIntent(context: Context, epoch: Long) = Intent(context, ChatResponseService::class.java).putExtra(EPOCH, epoch)
        internal fun requestIdleStop() { Handler(Looper.getMainLooper()).post { current?.stopIfIdle() } }
        internal fun requestForegroundStop(epoch: Long) {
            Handler(Looper.getMainLooper()).post {
                if (BackgroundResponseWork.returnedToForeground(epoch)) current?.retire()
            }
        }
        private const val EPOCH = "responseProtectionEpoch"
        private const val CHANNEL = "ripple_reply_work"
        internal const val NOTICE = 12602
        private const val STOP = "com.plasticbuild.ripple.STOP_BACKGROUND_REPLY"
    }
}
