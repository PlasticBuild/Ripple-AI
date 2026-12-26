package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import java.io.Closeable

/** Pauses capture-owned workers, not their cached bitmap/results, when their UI leaves. */
internal object CaptureWorkLifecycle {
    // A lease has its own identity, even for the same callbacks. In particular,
    // changing paused must never change its hash while it belongs to the set.
    private class Listener(val pause: Runnable, val resume: Runnable, var paused: Boolean = false)
    internal const val TRANSITION_MILLIS = 300L
    private val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<Listener>()
    private val started = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Activity, Boolean>())
    private var application: Application? = null
    private var guardWatch: Closeable? = null
    private var screenOn = true
    private fun canRun() = screenOn && application?.let { ScreenSessionDismissal.captureAllowed(it) } == true
    private val settle = Runnable { publish(canRun() && (started.isNotEmpty() || ExternalActivityGuard.blocksActivation)) }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn = intent.action != Intent.ACTION_SCREEN_OFF
            reconsider()
        }
    }
    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) { started.add(activity); reconsider() }
        override fun onActivityStopped(activity: Activity) {
            started.remove(activity)
            // A replacement Activity owns the same capture/translation session.
            if (!activity.isChangingConfigurations) reconsider()
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    @JvmStatic fun observe(context: Context, pause: Runnable, resume: Runnable): Closeable {
        // Worker-only/background analysis has its own charging/idle owner. This
        // observer is only for captures hosted by an Activity, including wrappers.
        val host = activity(context) ?: return Closeable { }
        val app = host.application ?: return Closeable { }
        if (application == null) {
            application = app
            screenOn = app.getSystemService(PowerManager::class.java)?.isInteractive != false
            app.registerActivityLifecycleCallbacks(callbacks)
            ContextCompat.registerReceiver(app, screen, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            guardWatch = ExternalActivityGuard.observeVisibility(Runnable { reconsider() })
        }
        if ((host as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState
                ?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) == true) started.add(host)
        val listener = Listener(pause, resume)
        listeners.add(listener)
        reconsider()
        return Closeable {
            if (listeners.remove(listener) && listeners.isEmpty()) resetForTest()
        }
    }

    private fun reconsider() {
        main.removeCallbacks(settle)
        when {
            // Screen-on can precede unlock. Do not restart OCR or a provider request on the lock screen.
            !canRun() -> publish(false)
            started.isNotEmpty() || ExternalActivityGuard.blocksActivation -> publish(true)
            else -> main.postDelayed(settle, TRANSITION_MILLIS)
        }
    }
    private fun publish(visible: Boolean) {
        listeners.toList().forEach { listener ->
            // Pausing one panel may also dismiss a sibling in this dispatch.
            if (listener in listeners && listener.paused == visible) {
                listener.paused = !visible
                if (visible) listener.resume.run() else listener.pause.run()
            }
        }
    }
    private fun activity(context: Context): Activity? {
        var current = context
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Context, Boolean>())
        while (seen.add(current)) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }
    internal fun resetForTest() {
        main.removeCallbacks(settle)
        guardWatch?.close(); guardWatch = null
        application?.let { app ->
            app.unregisterActivityLifecycleCallbacks(callbacks)
            runCatching { app.unregisterReceiver(screen) }
        }
        application = null; started.clear(); listeners.clear(); screenOn = true
    }
}
