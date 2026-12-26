package com.plasticbuild.ripple

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.io.Closeable

/** Installed only while an automatic job runs; user-requested work is unaffected. */
internal class IdleMaintenanceGuard(context: Context, private val owner: Job) : Closeable {
    private val app = context.applicationContext
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action in STOP_ACTIONS) owner.cancel(CancellationException("Maintenance yielded to device use"))
        }
    }

    init {
        val filter = IntentFilter().apply { STOP_ACTIONS.forEach(::addAction) }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
        registered = true
        // Close the race where the screen wakes between eligibility and registration.
        if (!screenIdle(app)) owner.cancel(CancellationException("Maintenance requires an idle screen"))
    }

    override fun close() {
        if (!registered) return
        registered = false
        try { app.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) { }
    }

    companion object {
        private val STOP_ACTIONS = setOf(Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT, Intent.ACTION_POWER_DISCONNECTED)
        // Check the persisted Stop switch before creating a runtime or scanning disk,
        // including a cold process started by Android's periodic job scheduler.
        fun automaticAiAllowed(context: Context): Boolean =
            !context.applicationContext.getSharedPreferences("circle_custom", 0).getBoolean("local_ai_stopped", false)

        fun screenIdle(context: Context): Boolean =
            context.getSystemService(PowerManager::class.java)?.isInteractive == false
    }
}
