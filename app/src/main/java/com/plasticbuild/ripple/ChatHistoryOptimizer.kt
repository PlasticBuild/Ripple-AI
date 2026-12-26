package com.plasticbuild.ripple

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/** Charging/Wi-Fi maintenance only. No cloud calls, downloads, continuous timers or foreground service. */
internal object ChatHistoryOptimizer {
    internal const val JOB_ID = 0x43545349
    private const val KEY = "chat_history_optimizer"
    private val requests = AtomicInteger()
    @Volatile private var current: Job? = null
    @Volatile private var initialized = false
    private val mutableStatus = MutableStateFlow("Waiting for charging and Wi-Fi")
    val status = mutableStatus.asStateFlow()
    fun enabled(context: Context) = WorkspaceStore.preferences(context).getBoolean(KEY, true)
    fun setEnabled(context: Context, enabled: Boolean) {
        WorkspaceStore.editPreferences(context) { it.putBoolean(KEY, enabled) }
        if (!enabled) current?.cancel()
        ensure(WorkspaceStore.base(context))
        mutableStatus.value = if (enabled) "Waiting for charging and Wi-Fi" else "Automatic optimization is off"
    }
    @Synchronized fun ensure(context: Context) {
        val app = context.applicationContext
        if (!initialized && app is Application) {
            initialized = true
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) { current?.cancel() }
                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })
        }
        try {
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            if (!enabled(app)) { scheduler.cancel(JOB_ID); return }
            // Replace jobs created before the idle-screen requirement was added.
            if (scheduler.getPendingJob(JOB_ID)?.isRequireDeviceIdle == true) return
            val network = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED).build()
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, ChatHistoryOptimizerJob::class.java))
                .setRequiredNetwork(network).setRequiresCharging(true).setRequiresBatteryNotLow(true).setRequiresDeviceIdle(true)
                .setPeriodic(6 * 60 * 60_000L, 60 * 60_000L).setPersisted(true).build())
        } catch (_: RuntimeException) { mutableStatus.value = "Android couldn't schedule optimization yet" }
    }
    suspend fun <T> foregroundRequest(block: suspend () -> T): T {
        requests.incrementAndGet()
        current?.cancel()
        try { return block() } finally { requests.decrementAndGet() }
    }
    internal fun foreground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return requests.get() > 0 || info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
    @Synchronized internal fun claimBackground(owner: Job): Boolean {
        if (current != null) return false // Cancellation is not completion: the old native call may still unwind.
        current = owner
        return true
    }
    @Synchronized internal fun releaseBackground(owner: Job) { if (current === owner) current = null }
    internal fun eligible(context: Context): Boolean {
        if (!IdleMaintenanceGuard.automaticAiAllowed(context)) return false
        if (!enabled(context) || !IdleMaintenanceGuard.screenIdle(context) ||
            context.getSystemService(BatteryManager::class.java)?.isCharging != true) return false
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return eligibleNetwork(caps)
    }
    internal fun eligibleNetwork(caps: NetworkCapabilities): Boolean {
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
    // A compression-only pass never loads a model and must not evict a warm chat.
    // The idle optimizer processes entries sequentially and shares one settling wait.
    internal class ModelUse(
        private val settle: suspend () -> Unit = { delay(2_000) },
        private val release: () -> Unit = { LocalVisionRuntime.releaseIfIdle() },
    ) {
        private var started = false
        suspend fun beforeGeneration(checkEligibility: () -> Unit) {
            currentCoroutineContext().ensureActive()
            checkEligibility()
            if (!started) {
                settle()
                currentCoroutineContext().ensureActive()
                checkEligibility()
                started = true
            }
        }
        fun finish() {
            if (!started) return
            started = false
            release()
        }
    }

    internal suspend fun run(context: Context) {
        val app = WorkspaceStore.base(context)
        val content = WorkspaceStore.bound(context)
        if (!eligible(app) || foreground()) return
        val owner = currentCoroutineContext()[Job] ?: return
        if (!claimBackground(owner)) return
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) { if (!eligible(app)) owner.cancel() }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { if (!eligible(app)) owner.cancel() }
        }
        val modelUse = ModelUse()
        var registered = false
        var idleGuard: IdleMaintenanceGuard? = null
        try {
            idleGuard = IdleMaintenanceGuard(app, owner)
            currentCoroutineContext().ensureActive()
            connectivity?.registerDefaultNetworkCallback(watcher); registered = connectivity != null
            mutableStatus.value = "Optimizing saved chats on this device"
            LocalVisionRuntime.automaticRequest(app) { withTimeout(120_000) {
                ChatHistoryStore.refresh(content)
                UserMemoryStore.refresh(content) // Retention runs even without models or automatic learning.
                currentCoroutineContext().ensureActive()
                if (!WorkspaceStore.isSelected(content) || !eligible(app) || foreground()) throw CancellationException("Maintenance yielded")
                val prefs = WorkspaceStore.preferences(content)
                val candidates = ChatHistoryStore.listForMaintenance(content).sortedBy { it.id }
                if (candidates.isEmpty()) {
                    WorkspaceStore.editPreferences(content) { it.putLong("chat_optimizer_last", System.currentTimeMillis()) }
                    mutableStatus.value = "No saved chats to optimize"
                    return@withTimeout
                }
                val cursor = prefs.getString("chat_optimizer_cursor", null)
                val split = candidates.indexOfFirst { it.id == cursor } + 1
                val ordered = candidates.drop(split) + candidates.take(split)
                var saved = 0L; var summaries = 0; var memories = 0
                val modelRoute = LocalModelManager.resolveForTask(app, LocalModelTask.MAINTENANCE)
                for (entry in ordered.take(3)) {
                    currentCoroutineContext().ensureActive()
                    if (!WorkspaceStore.isSelected(content) || !eligible(app) || foreground()) throw CancellationException("Maintenance yielded")
                    try {
                        saved += ChatHistoryStore.compress(content, entry.id)
                        val model = modelRoute?.files
                        val thermal = app.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
                        val memory = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it) }
                        if (model != null && !memory.lowMemory && thermal < PowerManager.THERMAL_STATUS_MODERATE) {
                            val chat = ChatHistoryStore.loadForMaintenance(content, entry.id)
                            if (chat != null) {
                                val generate: suspend (String, String) -> String = { system, user ->
                                    modelUse.beforeGeneration {
                                        if (!WorkspaceStore.isSelected(content) || !eligible(app) || foreground())
                                            throw CancellationException("Maintenance yielded")
                                    }
                                    LocalVisionRuntime.initialize(app)
                                    LocalModelManager.recordUse(requireNotNull(modelRoute))
                                    withTimeout(40_000) { LocalVisionRuntime.generate(model.modelPath, model.projectorPath,
                                        system, listOf(LocalVisionMessage("user", user))) {} }
                                }
                                if (ChatContextSummary.prepare(content, chat, generate)) summaries++
                                if (UserMemoryStore.autoLearn(content)) memories += UserMemoryStore.learn(content, chat, generate)
                            }
                        }
                    } catch (timeout: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive() // Individual model timeout may defer this chat.
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* One damaged/oversized chat must not block other originals. */ }
                    WorkspaceStore.editPreferences(content) { it.putString("chat_optimizer_cursor", entry.id) }
                }
                WorkspaceStore.editPreferences(content) { it.putLong("chat_optimizer_last", System.currentTimeMillis())
                    .putLong("chat_optimizer_saved_bytes", prefs.getLong("chat_optimizer_saved_bytes", 0) + saved) }
                mutableStatus.value = if (!LocalModelManager.hasUsableInstalledModel(app))
                    "History compressed; install local AI for context summaries and automatic memory"
                    else "Finished: ${saved / 1024} KB saved · $summaries summaries · $memories memory entries"
            } }
        } catch (cancelled: CancellationException) {
            if (WorkspaceStore.isSelected(content)) mutableStatus.value = if (enabled(content)) "Paused; waiting for charging, Wi-Fi and an idle app" else "Automatic optimization is off"
            throw cancelled
        } finally {
            idleGuard?.close()
            if (registered) try { connectivity?.unregisterNetworkCallback(watcher) } catch (_: RuntimeException) { }
            releaseBackground(owner)
            modelUse.finish()
        }
    }
}

class ChatHistoryOptimizerJob : JobService() {
    private val run = IdleMaintenanceRun()
    override fun onStartJob(params: JobParameters): Boolean {
        if (!ChatHistoryOptimizer.eligible(applicationContext)) return false
        run.start({ ChatHistoryOptimizer.run(applicationContext) }) { retry ->
            jobFinished(params, retry && IdleMaintenanceGuard.automaticAiAllowed(applicationContext) &&
                ChatHistoryOptimizer.enabled(applicationContext))
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        run.stop()
        return IdleMaintenanceGuard.automaticAiAllowed(applicationContext) && ChatHistoryOptimizer.enabled(applicationContext)
    }
    override fun onDestroy() { run.close(); super.onDestroy() }
}
