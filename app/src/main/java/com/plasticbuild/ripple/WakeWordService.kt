package com.plasticbuild.ripple

import android.app.ActivityManager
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
    private var lastStatus = "Starting Hey Ripple"
    @Volatile private var allowedNow = false
    private val lockedWake = LockedWakeRequest()
    private var cpuLock: PowerManager.WakeLock? = null
    private var cpuLockRenewAt = 0L
    private val refresh = object : Runnable {
        override fun run() {
            refreshEligibility()
            if (started) main.postDelayed(this, if (allowedNow) 1_000L else 2_000L)
        }
    }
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
            onStatus = { message -> main.post { if (started && allowedNow) status(message, message.startsWith("Listening")) } },
            onWake = { main.post {
                detector?.stop()
                if (started && allowedNow) {
                    val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
                    val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
                    if (locked || !interactive) {
                        lockedWake.arm(SystemClock.elapsedRealtime())
                        status("Hey Ripple heard · unlock to talk", false)
                        // This activity contains only an unlock cue, never a chat,
                        // screenshot, captured speech, or location. If Android
                        // prevents a background launch, the notification is the fallback.
                        runCatching { startActivity(WakeWordUnlockActivity.intent(this)) }
                    } else {
                        status(if (WakeWordRuntime.assistantVisibleOrStarting()) "Resuming microphone" else "Opening assistant", false)
                        WakeWordRuntime.activate(this)
                    }
                    refreshEligibility()
                }
            } },
            onFailure = { main.post {
                if (started) {
                    status("Wake listening stopped. Open its settings to try again.", false)
                    stopListening()
                }
            } })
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
            audio?.addOnModeChangedListener(mainExecutor, listener)
            removeModeListener = { audio?.removeOnModeChangedListener(listener) }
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
            main.removeCallbacks(refresh)
            refresh.run()
        } catch (_: Exception) {
            WakeWordRuntime.publish("Android did not allow wake listening. Open Ripple and check microphone access.", false)
            stopListening()
        }
        return START_NOT_STICKY
    }

    internal fun refreshEligibility() {
        if (!started) return
        val foreground = WakeWordPreferences.foreground(this)
        val background = WakeWordPreferences.background(this)
        if (!foreground && !background) { stopListening(); return }
        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val mode = getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        val environment = WakeWordEnvironment(
            enabled = foreground || background,
            microphoneAllowed = WakeWordRuntime.microphoneAllowed(this),
            interactive = power?.isInteractive == true, locked = keyguard?.isKeyguardLocked != false,
            inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE,
            assistantVisible = WakeWordRuntime.assistantNeedsMicrophone(), appVisible = WakeWordRuntime.appVisible(),
            backgroundEnabled = background, defaultAssistant = WakeWordRuntime.backgroundAssistantReady(this),
            powerSave = power?.isPowerSaveMode == true, lowMemory = memory.lowMemory,
            foregroundEnabled = foreground,
        )
        val pause = WakeWordPolicy.suspension(environment)
        allowedNow = pause == null
        if (resumeLockedWake()) return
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

    internal fun resumeLockedWake(): Boolean {
        val unlocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            getSystemService(PowerManager::class.java)?.isInteractive == true
        val permitted = started && WakeWordPreferences.background(this) && WakeWordRuntime.backgroundAssistantReady(this) &&
            WakeWordRuntime.microphoneAllowed(this)
        if (!lockedWake.claim(SystemClock.elapsedRealtime(), unlocked, permitted)) return false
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
        if (lastStatus == message) return
        lastStatus = message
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
        removeModeListener?.invoke()
        removeModeListener = null
        WakeWordRuntime.detached(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
