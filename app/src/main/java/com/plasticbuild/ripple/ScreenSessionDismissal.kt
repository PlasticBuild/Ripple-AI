package com.plasticbuild.ripple

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import java.io.Closeable

/** A capture is a foreground session, never a surface to restore after locking the phone. */
internal class ScreenSessionDismissal(
    context: Context,
    private val dismiss: Runnable,
    allowLockedInvocation: Boolean = false,
) : Closeable {
    private val app = context.applicationContext ?: context
    private val initiallyLocked = allowLockedInvocation && locked(app)
    private var hasUnlocked = !initiallyLocked
    private var dismissed = false
    private var registered = true
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) dismissOnce() else check()
        }
    }

    init {
        ContextCompat.registerReceiver(app, receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Lifecycle fallback covers a missed broadcast or a capture opened while already locked. */
    fun check(): Boolean {
        if (!dismissed) {
            val nowLocked = locked(app)
            if (!nowLocked) hasUnlocked = true
            // A newly invoked lock-screen assistant remains supported. Locking
            // an existing unlocked session, or turning its display off, ends it.
            if (!interactive(app) || (nowLocked && (!initiallyLocked || hasUnlocked))) dismissOnce()
        }
        return !dismissed
    }

    private fun dismissOnce() {
        if (dismissed) return
        dismissed = true
        dismiss.run()
    }

    override fun close() {
        if (!registered) return
        registered = false
        app.unregisterReceiver(receiver)
    }

    companion object {
        @JvmStatic internal fun interactive(context: Context): Boolean =
            context.getSystemService(PowerManager::class.java)?.isInteractive != false
        @JvmStatic internal fun locked(context: Context): Boolean =
            context.getSystemService(KeyguardManager::class.java)?.let { it.isDeviceLocked || it.isKeyguardLocked } == true
        @JvmStatic internal fun captureAllowed(context: Context): Boolean = interactive(context) && !locked(context)
    }
}
