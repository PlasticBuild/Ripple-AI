package com.plasticbuild.ripple

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat

/** Finite visible protection for the main-process document server while AuthTab is in front. */
class AssistantPdfJobKeepAliveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var ownerId: String? = null
    private var retiring = false
    private val deadline = Runnable { fail("Document processing reached its time limit. Your original files are unchanged.") }

    override fun onCreate() { super.onCreate(); current = this }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owner = active
        if (owner == null) { retire(); return START_NOT_STICKY }
        val request = intent ?: run {
            fail("The private document request ended. Send it again."); return START_NOT_STICKY
        }
        val id = request.getStringExtra(AssistantPdfJobs.EXTRA_ID)
        if (id != owner.id) return START_NOT_STICKY
        if (request.action == CANCEL) { fail("Document processing was canceled. Your original files are unchanged."); return START_NOT_STICKY }
        if (retiring || request.action != START || !AssistantPdfJobs.hasActiveJob()) {
            fail("The private document request ended. Send it again."); return START_NOT_STICKY
        }
        if (ownerId != null) return START_NOT_STICKY
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Document processing", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Visible during a finite document operation requested in chat"; setSound(null, null) })
            val cancel = PendingIntent.getService(this, 130, Intent(this, AssistantPdfJobKeepAliveService::class.java)
                .setAction(CANCEL).putExtra(AssistantPdfJobs.EXTRA_ID, owner.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
                PendingIntent.getActivity(this, 130, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val notice = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("Ripple is working on your document").setContentText("On this device · Cancel stops this operation")
                .setOnlyAlertOnce(true).setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
                .apply { launch?.let(::setContentIntent) }.build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            else startForeground(NOTICE, notice)
            ownerId = owner.id
            main.postDelayed(deadline, LIMIT_MILLIS)
            owner.onReady()
        } catch (_: Exception) { fail("Android could not keep this private document operation active. Try again with Ripple open.") }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int) = fail("Android stopped this document operation at its time limit.")
    override fun onTimeout(startId: Int, fgsType: Int) = fail("Android stopped this document operation at its time limit.")
    override fun onTaskRemoved(rootIntent: Intent?) { fail("The document request was closed."); super.onTaskRemoved(rootIntent) }
    private fun fail(message: String) {
        val owner = active?.takeIf { ownerId == null || it.id == ownerId }
        if (owner != null) {
            active = null
            AssistantPdfJobs.cancelActive(owner.id, message)
            owner.onFailure(message)
        }
        retire()
    }
    private fun retire() {
        retiring = true; main.removeCallbacks(deadline)
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    override fun onDestroy() {
        main.removeCallbacks(deadline)
        if (current === this) current = null
        val owner = active?.takeIf { ownerId == null || it.id == ownerId }
        if (owner != null) {
            active = null
            AssistantPdfJobs.cancelActive(owner.id, "The private document service ended. Your original files are unchanged.")
            owner.onFailure("The private document service ended. Your original files are unchanged.")
        }
        super.onDestroy()
    }

    companion object {
        // Leaves a margin before Android's approximately three-minute shortService limit.
        internal const val LIMIT_MILLIS = 145_000L
        private const val CHANNEL = "ripple_document_work"
        private const val NOTICE = 13002
        private const val START = "com.plasticbuild.ripple.START_DOCUMENT_JOB"
        private const val CANCEL = "com.plasticbuild.ripple.CANCEL_DOCUMENT_JOB"
        private data class Owner(val id: String, val onReady: () -> Unit, val onFailure: (String) -> Unit)
        private var active: Owner? = null
        private var current: AssistantPdfJobKeepAliveService? = null

        /** Main thread only, called while the request owner is resumed, before opening AuthTab. */
        internal fun begin(context: Context, id: String, onReady: () -> Unit, onFailure: (String) -> Unit) {
            if (active != null || current?.retiring == true) {
                onFailure("Another document operation is still closing. Try again."); return
            }
            val owner = Owner(id, onReady, onFailure)
            active = owner
            try {
                ContextCompat.startForegroundService(context, Intent(context, AssistantPdfJobKeepAliveService::class.java)
                    .setAction(START).putExtra(AssistantPdfJobs.EXTRA_ID, id))
            } catch (_: Exception) {
                if (active === owner) active = null
                onFailure("Android could not start this private document operation. Keep Ripple open and try again.")
            }
        }
        internal fun end(context: Context, id: String) {
            if (active?.id != id) return
            active = null
            current?.retire() ?: context.stopService(Intent(context, AssistantPdfJobKeepAliveService::class.java))
        }
    }
}
