package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.plasticbuild.ripple.MainActivity

/** Explicit opt-in microphone FGS. Idle/suspended listening never retains a Whisper context. */
class WakeWordService : Service() {
    internal companion object {
        const val START = "com.plasticbuild.ripple.wake.START"
        private const val STOP = "com.plasticbuild.ripple.wake.STOP"
        const val CHANNEL = "ripple_wake_word_quiet"
        private const val NOTIFICATION = 12201
    }
    private val main = Handler(Looper.getMainLooper())
    private var detector: WakeWordDetector? = null
    private var started = false
    private var receiverRegistered = false
    @Volatile private var allowedNow = false
    private val lockedWake = LockedWakeRequest()
    private var cpuLock: PowerManager.WakeLock? = null
    private var cpuLockRenewAt = 0L
    private val refresh = Runnable { refreshEligibility() }
    private var removeMicListener: (() -> Unit)? = null
    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { refreshEligibility() }
    }
    private var removeModeListener: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        WakeWordRuntime.initialize(this)
        WakeWordRuntime.attached(this)
        detector = WakeWordDetector({ WakeWordAudioRecord(applicationContext) }, { WakeWordNativeDecoder(applicationContext) },
            allowed = { allowedNow && !WakeWordRuntime.assistantNeedsMicrophone() },
            onStatus = { message -> if (started && allowedNow) status(message, message.startsWith("Listening")) },
            onWake = ::handleWake,
            onFailure = {
                if (started && allowedNow) {
                    status("Wake listening stopped. Open its settings to try again.", false)
                    stopListening()
                }
            },
            delivery = java.util.concurrent.Executor { task -> main.post(task) })
        ContextCompat.registerReceiver(this, screenEvents, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        if (Build.VERSION.SDK_INT >= 31) {
            val audio = getSystemService(AudioManager::class.java)
            val listener = AudioManager.OnModeChangedListener { refreshEligibility() }
            if (audio != null) runCatching {
                audio.addOnModeChangedListener(mainExecutor, listener)
                removeModeListener = { audio.removeOnModeChangedListener(listener) }
            }
            val ops = getSystemService(AppOpsManager::class.java)
            val mic = AppOpsManager.OnOpChangedListener { _, _ -> main.post(refresh) }
            if (ops != null) runCatching {
                ops.startWatchingMode(AppOpsManager.OPSTR_RECORD_AUDIO, packageName, mic)
                removeMicListener = { ops.stopWatchingMode(mic) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            WakeWordPreferences.disable(this)
            WakeWordRuntime.publish("Hey Ripple is off", false)
            stopListening()
            return START_NOT_STICKY
        }
        if (intent?.action != START || !WakeWordRuntime.microphoneAllowed(this) ||
            (!WakeWordPreferences.foreground(this) && !WakeWordPreferences.background(this))) {
            stopListening()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Ripple voice activation", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Optional on-device microphone service"; setShowBadge(false); setSound(null, null); enableVibration(false) })
            ServiceCompat.startForeground(this, NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            started = true
            refreshEligibility()
        } catch (_: Exception) {
            WakeWordRuntime.publish("Android did not allow wake listening. Open Ripple and check microphone access.", false)
            stopListening()
        }
        return START_NOT_STICKY
    }

    private fun handleWake() {
        if (!started) return
        // Recheck live state on the main thread, including calls and a screen-off event
        // that may have overtaken recognition while its callback was queued.
        val state = environment()
        if (WakeWordPolicy.suspension(state) == null) {
            if (state.locked || !state.interactive) {
                lockedWake.arm(SystemClock.elapsedRealtime())
                status("Hey Ripple heard · unlock to talk", false)
                // A background launch can be blocked. The notification keeps the unlock action.
                runCatching { startActivity(WakeWordUnlockActivity.intent(this)) }
            } else {
                status(if (WakeWordRuntime.assistantVisibleOrStarting()) "Resuming microphone" else "Opening assistant", false)
                WakeWordRuntime.activate(this)
            }
        }
        refreshEligibility()
    }

    private fun environment(): WakeWordEnvironment {
        val foreground = WakeWordPreferences.foreground(this)
        val background = WakeWordPreferences.background(this)
        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val mode = getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        return WakeWordEnvironment(
            enabled = foreground || background,
            microphoneAllowed = WakeWordRuntime.microphoneAllowed(this),
            interactive = power?.isInteractive == true, locked = keyguard?.isKeyguardLocked != false,
            inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE,
            assistantVisible = WakeWordRuntime.assistantNeedsMicrophone(), appVisible = WakeWordRuntime.appVisible(),
            backgroundEnabled = background, defaultAssistant = background && WakeWordRuntime.backgroundAssistantReady(this),
            powerSave = power?.isPowerSaveMode == true, lowMemory = memory.lowMemory,
            foregroundEnabled = foreground,
        )
    }

    internal fun refreshEligibility() {
        if (!started) return
        val environment = environment()
        if (!environment.enabled) { stopListening(); return }
        val pause = WakeWordPolicy.suspension(environment)
        allowedNow = pause == null
        // Schedule before a locked wake can activate the assistant and re-enter this method.
        main.removeCallbacks(refresh)
        main.postDelayed(refresh, WakeWordPolicy.recheckMillis(pause,
            observersReady = removeModeListener != null && removeMicListener != null,
            pendingUnlock = lockedWake.pending(SystemClock.elapsedRealtime())))
        if (resumeLockedWake(environment)) return
        if (lockedWake.pending(SystemClock.elapsedRealtime()) && pause == null) {
            detector?.stop()
            releaseCpuLock()
            status("Hey Ripple heard · unlock to talk", false)
            return
        }
        if (pause == null && !environment.interactive) holdCpuLock() else releaseCpuLock()
        if (pause != null) {
            detector?.stop()
            status(pause.message, false)
        } else if (detector?.running != true) detector?.start()
    }

    internal fun resumeLockedWake(): Boolean =
        started && lockedWake.pending(SystemClock.elapsedRealtime()) && resumeLockedWake(environment())

    private fun resumeLockedWake(state: WakeWordEnvironment): Boolean {
        if (!lockedWake.claim(SystemClock.elapsedRealtime(), state, started)) return false
        detector?.stop()
        releaseCpuLock()
        status("Opening assistant", false)
        return WakeWordRuntime.activate(this)
    }

    internal fun cancelLockedWake() {
        lockedWake.clear()
        refreshEligibility()
    }

    internal fun resumeAfterUnlockCue() {
        // Let the isolated authentication cue leave before the assistant takes
        // a screenshot. Lifecycle/USER_PRESENT callbacks cannot claim it early.
        lockedWake.deferUntil(SystemClock.elapsedRealtime())
        main.postDelayed({ resumeLockedWake() }, 180L)
    }

    private fun holdCpuLock() {
        val now = SystemClock.elapsedRealtime()
        if (cpuLock?.isHeld == true && now < cpuLockRenewAt) return
        runCatching {
            val lock = cpuLock ?: getSystemService(PowerManager::class.java)?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "Ripple:OptionalWakeListening")?.apply { setReferenceCounted(false) }?.also { cpuLock = it }
            lock?.acquire(10 * 60_000L)
            cpuLockRenewAt = now + 9 * 60_000L
        }.onFailure { releaseCpuLock() }
    }
    private fun releaseCpuLock() {
        runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
        cpuLockRenewAt = 0L
    }

    private fun status(message: String, listening: Boolean) {
        WakeWordRuntime.publish(message, listening)
        // A pending cue can expire while the same pause message is still showing.
        // Detailed listening/noise status belongs in Settings. Do not keep
        // replacing a dismissed notification on every audio-state transition.
        val pending = lockedWake.pending(SystemClock.elapsedRealtime())
        if (pending != notifiedUnlockPending) {
            notifiedUnlockPending = pending
            if (started && WakeWordRuntime.notificationsAllowed(this))
                runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION, notification()) }
        }
    }

    private var notifiedUnlockPending = false

    internal fun notification(): Notification {
        val target = if (lockedWake.pending(SystemClock.elapsedRealtime())) WakeWordUnlockActivity.intent(this) else MainActivity.settingsIntent(this)
        val open = PendingIntent.getActivity(this, 0, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, WakeWordService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ripple voice activation").setContentText(if (lockedWake.pending(SystemClock.elapsedRealtime())) "Unlock to talk to your assistant" else "On-device microphone service").setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true).setOnlyAlertOnce(true).setPriority(Notification.PRIORITY_LOW)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setDefaults(0).setSound(null)
            .addAction(Notification.Action.Builder(null, "Stop listening", stop).build()).build()
    }

    private fun stopListening() {
        started = false
        allowedNow = false
        lockedWake.clear()
        releaseCpuLock()
        main.removeCallbacks(refresh)
        detector?.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        started = false
        allowedNow = false
        lockedWake.clear()
        releaseCpuLock()
        main.removeCallbacksAndMessages(null)
        detector?.close()
        detector = null
        if (receiverRegistered) { unregisterReceiver(screenEvents); receiverRegistered = false }
        runCatching { removeModeListener?.invoke() }
        runCatching { removeMicListener?.invoke() }
        removeMicListener = null
        removeModeListener = null
        WakeWordRuntime.detached(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
