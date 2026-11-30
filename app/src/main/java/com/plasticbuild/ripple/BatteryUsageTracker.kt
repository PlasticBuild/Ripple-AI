package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import java.util.Collections
import java.util.IdentityHashMap

internal data class BatterySessionSnapshot(
    val startedAtMillis: Long,
    val elapsedMillis: Long,
    val foregroundMillis: Long,
    val processCpuMillis: Long,
    val batteryPercent: Int?,
    val pluggedIn: Boolean?,
    val observedDischargePoints: Int,
    val observedDischargeMicroAmpHours: Long?,
    val batterySamples: Long
)

/** Event-driven process-session measurements. Battery changes belong to the whole device. */
internal object BatteryUsageTracker {
    private var initialized = false
    private var startedAtMillis = 0L
    private var began = 0L
    private var cpuBegan = 0L
    private var foregroundBegan: Long? = null
    private var foregroundMillis = 0L
    private var level: Int? = null
    private var plugged: Boolean? = null
    private var chargeCounter: Long? = null
    private var counterSupported = false
    private var dischargePoints = 0
    private var dischargeMicroAmpHours = 0L
    private var samples = 0L
    private val startedActivities = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())

    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        val app = context.applicationContext as? Application ?: return
        initialized = true
        resetMeasurements()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = synchronized(this@BatteryUsageTracker) {
                if (startedActivities.add(activity) && startedActivities.size == 1) foregroundBegan = SystemClock.elapsedRealtime()
            }
            override fun onActivityStopped(activity: Activity) = synchronized(this@BatteryUsageTracker) {
                if (startedActivities.remove(activity) && startedActivities.isEmpty()) {
                    foregroundBegan?.let { foregroundMillis += SystemClock.elapsedRealtime() - it }
                    foregroundBegan = null
                }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = onActivityStopped(activity)
        })
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = record(context, intent)
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    @Synchronized private fun record(context: Context, intent: Intent) {
        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val nextLevel = if (rawLevel >= 0 && scale > 0) ((rawLevel * 100L) / scale).toInt().coerceIn(0, 100) else null
        val nextPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1).takeIf { it >= 0 }?.let { it != 0 }
        val rawCounter = runCatching {
            context.getSystemService(BatteryManager::class.java)?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        }.getOrNull()
        val nextCounter = rawCounter?.takeIf { it > 0 }
        if (nextCounter != null) counterSupported = true
        // Ignore charging transitions and rising readings. These are coarse observed deltas,
        // not a model of battery capacity, power, or energy attributable to Ripple.
        if (plugged == false && nextPlugged == false) {
            if (level != null && nextLevel != null) dischargePoints += (level!! - nextLevel).coerceAtLeast(0)
            if (chargeCounter != null && nextCounter != null) dischargeMicroAmpHours += (chargeCounter!! - nextCounter).coerceAtLeast(0)
        }
        level = nextLevel; plugged = nextPlugged; chargeCounter = nextCounter; samples++
    }

    @Synchronized fun snapshot(context: Context): BatterySessionSnapshot {
        initialize(context)
        val now = SystemClock.elapsedRealtime()
        return BatterySessionSnapshot(startedAtMillis, (now - began).coerceAtLeast(0),
            foregroundMillis + (foregroundBegan?.let { now - it } ?: 0),
            (Process.getElapsedCpuTime() - cpuBegan).coerceAtLeast(0), level, plugged,
            dischargePoints, dischargeMicroAmpHours.takeIf { counterSupported }, samples)
    }

    @Synchronized fun reset(context: Context) {
        initialize(context)
        // Take a fresh baseline so a later broadcast cannot add pre-reset discharge.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery != null) record(context, battery)
        else { level = null; plugged = null; chargeCounter = null }
        resetMeasurements()
    }

    private fun resetMeasurements() {
        startedAtMillis = System.currentTimeMillis(); began = SystemClock.elapsedRealtime()
        cpuBegan = Process.getElapsedCpuTime(); foregroundMillis = 0L
        foregroundBegan = began.takeIf { startedActivities.isNotEmpty() }
        dischargePoints = 0; dischargeMicroAmpHours = 0; samples = 0
    }
}
