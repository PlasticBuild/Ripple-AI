package com.plasticbuild.ripple

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.plasticbuild.ripple.RippleVoiceService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

internal object WakeWordPreferences {
    private const val FOREGROUND = "wake_word_foreground"
    private const val BACKGROUND = "wake_word_background"
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun foreground(context: Context) = prefs(context).getBoolean(FOREGROUND, false)
    fun background(context: Context) = prefs(context).getBoolean(BACKGROUND, false)
    fun setForeground(context: Context, value: Boolean) { prefs(context).edit().putBoolean(FOREGROUND, value).apply() }
    fun setBackground(context: Context, value: Boolean) { prefs(context).edit().putBoolean(BACKGROUND, value).apply() }
    fun disable(context: Context) { prefs(context).edit().putBoolean(FOREGROUND, false).putBoolean(BACKGROUND, false).apply() }
    // Android also delivers a null key when the entire preferences file is cleared.
    fun relevant(key: String?) = key == null || key == FOREGROUND || key == BACKGROUND
}

internal data class WakeWordUiState(val listening: Boolean = false, val status: String = "Hey Ripple is off")

/** No boot receiver or sticky restart. Only a visible user interaction starts microphone capture. */
internal object WakeWordRuntime {
    private val main = Handler(Looper.getMainLooper())
    private val resumed = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private val microphoneOwners = Collections.newSetFromMap(WeakHashMap<Context, Boolean>())
    private val mutableState = MutableStateFlow(WakeWordUiState())
    val state: StateFlow<WakeWordUiState> = mutableState
    private var application: Application? = null
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var listeningService: WeakReference<WakeWordService>? = null
    private var voiceService: WeakReference<RippleVoiceService>? = null
    private var assistantOwner: WeakReference<Context>? = null
    private var startPending = false
    @Volatile private var visible = false
    @Volatile private var assistantOpen = false
    @Volatile private var assistantStarting = false
    @Volatile private var assistantWakeEligible = false
    @Volatile private var assistantMicrophoneOwned = false
    private var assistantResume: (() -> Unit)? = null
    private val expireAssistantStart = Runnable {
        if (assistantStarting && !assistantOpen) {
            assistantStarting = false
            publish("The assistant did not open. Try the phone’s assistant gesture.", false)
            listeningService?.get()?.refreshEligibility()
        }
    }
    private val foregroundChanged = Runnable { reconcile() }
    private val preferencesUpdated = Runnable { reconcile() }

    fun initialize(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { initialize(context.applicationContext) }; return }
        if (application != null) return
        val app = context.applicationContext as? Application ?: return
        application = app
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumed.add(activity)
                visible = resumed.isNotEmpty()
                reconcile()
            }
            private fun leave(activity: Activity) {
                // A pause is normally followed by destroy. Only the last resumed
                // activity leaving changes visibility, including in split screen.
                if (!resumed.remove(activity) || resumed.isNotEmpty()) return
                visible = false
                val service = listeningService?.get()
                if (service == null && !startPending) return
                // Re-evaluate capture now. Only defer the service stop for a handover.
                service?.refreshEligibility()
                main.postDelayed(foregroundChanged, 300L)
            }
            override fun onActivityPaused(activity: Activity) = leave(activity)
            override fun onActivityDestroyed(activity: Activity) = leave(activity)
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        val preferences = app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (WakeWordPreferences.relevant(key)) {
                main.removeCallbacks(preferencesUpdated)
                main.post(preferencesUpdated)
            }
        }.also(preferences::registerOnSharedPreferenceChangeListener)
    }

    fun appVisible() = visible
    fun assistantVisibleOrStarting() = assistantOpen || assistantStarting
    fun assistantNeedsMicrophone() = assistantMicrophoneOwned || assistantStarting || (assistantOpen && !assistantWakeEligible)

    /** Capture ownership outlives Activity pause until the capture lane acknowledges release. */
    fun assistantMicrophoneOwned(context: Context, owned: Boolean) {
        if (owned) microphoneOwners.add(context) else microphoneOwners.remove(context)
        val changed = assistantMicrophoneOwned != microphoneOwners.isNotEmpty()
        assistantMicrophoneOwned = microphoneOwners.isNotEmpty()
        if (changed) listeningService?.get()?.refreshEligibility()
    }

    fun assistantVisible(context: Context, shown: Boolean) {
        initialize(context)
        if (shown) {
            assistantOwner = WeakReference(context); assistantOpen = true
            assistantWakeEligible = false; assistantResume = null
        } else if (assistantOwner?.get() === context) {
            assistantOwner = null; assistantOpen = false
            assistantWakeEligible = false; assistantResume = null
        }
        if (shown) { assistantStarting = false; main.removeCallbacks(expireAssistantStart) }
        listeningService?.get()?.refreshEligibility()
    }

    /** Only a muted, idle visible assistant may lend its microphone to the wake detector. */
    fun assistantWakeReady(context: Context, ready: Boolean, resume: (() -> Unit)? = null) {
        if (!assistantOpen || assistantOwner?.get() !== context) return
        val eligible = ready && resume != null
        val changed = assistantWakeEligible != eligible
        assistantWakeEligible = eligible
        assistantResume = resume.takeIf { eligible }
        if (changed) listeningService?.get()?.refreshEligibility()
    }

    fun bindVoiceService(service: RippleVoiceService) {
        initialize(service)
        voiceService = WeakReference(service)
        listeningService?.get()?.refreshEligibility()
    }

    fun unbindVoiceService(service: RippleVoiceService) {
        if (voiceService?.get() === service) voiceService = null
        listeningService?.get()?.refreshEligibility()
    }

    fun defaultAssistant(context: Context): Boolean = runCatching {
        VoiceInteractionService.isActiveService(context, ComponentName(context, RippleVoiceService::class.java))
    }.getOrDefault(false)

    fun backgroundAssistantReady(context: Context) = voiceService?.get() != null && defaultAssistant(context)
    fun microphoneAllowed(context: Context) = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    fun notificationsAllowed(context: Context) =
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** Called after an explicit toggle/permission result, while settings is still visible. */
    fun preferencesChanged(context: Context) {
        initialize(context)
        reconcile()
    }

    internal fun attached(service: WakeWordService) { startPending = false; listeningService = WeakReference(service) }
    internal fun detached(service: WakeWordService) {
        if (listeningService?.get() === service) { listeningService = null; startPending = false }
    }
    internal fun resumeLockedWake() = listeningService?.get()?.resumeLockedWake() == true
    internal fun cancelLockedWake() { listeningService?.get()?.cancelLockedWake() }
    internal fun resumeAfterUnlockCue() { listeningService?.get()?.resumeAfterUnlockCue() }

    internal fun publish(status: String, listening: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) mutableState.value = WakeWordUiState(listening, status)
        else main.post { mutableState.value = WakeWordUiState(listening, status) }
    }

    internal fun activate(context: Context): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (assistantStarting || assistantMicrophoneOwned) return false
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        if (keyguard?.isKeyguardLocked != false || power?.isInteractive != true) return false
        val foreground = appVisible()
        if (assistantOpen) {
            if (!foreground || !WakeWordPreferences.foreground(context) || !assistantWakeEligible) return false
            val resume = assistantResume ?: return false
            assistantWakeEligible = false; assistantResume = null
            listeningService?.get()?.refreshEligibility()
            return try { resume(); true } catch (_: Exception) {
                publish("Tap the microphone to resume listening.", false)
                false
            }
        }
        if (!foreground && (!WakeWordPreferences.background(context) || !backgroundAssistantReady(context))) return false
        assistantStarting = true
        main.removeCallbacks(expireAssistantStart)
        main.postDelayed(expireAssistantStart, 5_000L)
        listeningService?.get()?.refreshEligibility()
        return try {
            val systemAssistant = voiceService?.get()?.takeIf { defaultAssistant(context) }
            if (systemAssistant != null) {
                systemAssistant.showSession(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
            } else {
                // This branch is permitted only while our app is visible; never bypass background launch rules.
                check(foreground)
                val request = AssistantLaunchCapture.begin()
                AssistantLaunchCapture.completeWithoutScreenshot(request)
                try { context.startActivity(AssistantActivity.intent(context, request)) }
                catch (error: Exception) { AssistantLaunchCapture.close(request); throw error }
            }
            true
        } catch (_: Exception) {
            assistantStarting = false
            main.removeCallbacks(expireAssistantStart)
            publish("The assistant could not open. Try the phone’s assistant gesture.", false)
            false
        }
    }

    private fun reconcile() {
        val app = application ?: return
        // Read the current settings once, including an explicit UI change which
        // may have also queued both preference keys and a lifecycle callback.
        main.removeCallbacks(foregroundChanged)
        main.removeCallbacks(preferencesUpdated)
        val foreground = WakeWordPreferences.foreground(app)
        val background = WakeWordPreferences.background(app)
        val keepRunning = (visible && (foreground || background)) || (background && defaultAssistant(app))
        if (!keepRunning) {
            if (listeningService?.get() != null || startPending) app.stopService(Intent(app, WakeWordService::class.java))
            startPending = false
            publish(if (foreground || background) "Hey Ripple is paused while Ripple is closed" else "Hey Ripple is off", false)
            return
        }
        listeningService?.get()?.let { it.refreshEligibility(); return }
        if (startPending) return
        // Existing opt-in resumes only after the app is opened. No receiver starts an FGS in the background.
        if (!visible) return
        if (!microphoneAllowed(app)) {
            publish("Allow microphone access to use Hey Ripple", false)
            return
        }
        try {
            publish("Starting Hey Ripple", false)
            startPending = true
            ContextCompat.startForegroundService(app, Intent(app, WakeWordService::class.java).setAction(WakeWordService.START))
        } catch (_: Exception) { startPending = false; publish("Android did not allow wake listening to start. Open Ripple and try again.", false) }
    }
}
