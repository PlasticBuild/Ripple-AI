package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import com.plasticbuild.ripple.RippleAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * A result launcher owns a lease until its camera/document picker returns. Activation
 * windows must be absent there: forwarding an injected tap is not equivalent to the
 * original touch, and external apps may deliberately reject obscured/injected touches.
 *
 * Only task and target-package visibility are observed. No screen content, search text
 * or external documents are retained. A saved lease survives host recreation and service/process restart;
 * it is inactive at Home and clears on result, host resume, or task removal.
 * All entry points run on Android's main thread, like activity-result callbacks.
 */
internal object ExternalActivityGuard {
    private data class Lease(val token: String, val taskId: Int, val host: String, var visible: Boolean = true,
                             var targetPackage: String? = null)
    private val packageNamePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    private val leases = linkedMapOf<String, Lease>()
    private var application: Application? = null
    private var callbacks: Application.ActivityLifecycleCallbacks? = null
    private var state: AtomicFile? = null
    private val visibilityWatchers = linkedSetOf<Runnable>()
    val trackingVisibility: Boolean get() = leases.isNotEmpty()
    val blocksActivation: Boolean get() = leases.values.any { it.visible }

    internal fun observeVisibility(action: Runnable): java.io.Closeable {
        visibilityWatchers.add(action)
        return java.io.Closeable { visibilityWatchers.remove(action) }
    }

    fun initialize(context: Context) {
        if (application != null) return
        val app = context.applicationContext as? Application ?: return
        application = app
        state = AtomicFile(File(app.noBackupFilesDir, "external-activity-leases.json"))
        readState(app)
        callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = hostReturned(activity)
            override fun onActivityDestroyed(activity: Activity) {
                if (activity.isFinishing && !activity.isChangingConfigurations) hostReturned(activity)
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        }.also(app::registerActivityLifecycleCallbacks)
    }

    /** Call immediately before launch; retain the returned token in saved instance state. */
    fun begin(context: Context, targetPackage: String? = null): String {
        val host = activity(context) ?: error("An activity is required to open an attachment picker")
        require(targetPackage == null || (targetPackage.length <= 255 && packageNamePattern.matches(targetPackage)))
        initialize(host)
        val token = UUID.randomUUID().toString()
        // A host can only have one foreground result launcher. A late result from its
        // previous launcher must not unlock the replacement (finish matches the token).
        leases.values.removeAll { it.taskId == host.taskId }
        leases[token] = Lease(token, host.taskId, host.componentName.flattenToString(), targetPackage = targetPackage)
        persist()
        notifyService()
        return token
    }

    /** Call even for a canceled result or a launch exception. Null/stale tokens are safe. */
    fun finish(context: Context, token: String?) {
        initialize(context)
        if (token != null && leases.remove(token) != null) {
            persist()
            notifyService()
        }
    }

    /** Main-process IPC entry for a standalone PDF activity's nested document picker. */
    internal fun retarget(context: Context, token: String, targetPackage: String?): Boolean {
        initialize(context)
        if (targetPackage != null && (targetPackage.length > 255 || !packageNamePattern.matches(targetPackage))) return false
        val lease = leases[token] ?: return false
        lease.targetPackage = targetPackage
        lease.visible = true
        persist(); notifyService()
        return true
    }

    private fun hostReturned(activity: Activity) {
        val component = activity.componentName.flattenToString()
        if (leases.values.removeAll { it.taskId == activity.taskId && it.host == component }) {
            persist()
            notifyService()
        }
    }

    /** Invoked once on service connection and on window transitions while a lease exists. */
    fun refreshVisibility(service: AccessibilityService): Boolean {
        initialize(service)
        if (leases.isEmpty()) return false
        val tasks = runCatching {
            service.getSystemService(ActivityManager::class.java)?.appTasks?.mapNotNull { it.taskInfo }
        }.getOrNull() ?: return false
        val oldBlocked = blocksActivation
        var removed = false
        val iterator = leases.values.iterator()
        while (iterator.hasNext()) {
            val lease = iterator.next()
            val task = tasks.firstOrNull { it.taskId == lease.taskId }
            if (task == null) {
                iterator.remove()
                removed = true
                continue
            }
            val hostVisible = if (Build.VERSION.SDK_INT >= 32) task.isVisible else {
                val topPackage = task.topActivity?.packageName
                if (topPackage == null) null else OverlayNavigation.legacyWindowVisibility(
                    topPackage, runCatching { service.windows }.getOrDefault(emptyList()),
                )
            }
            // NEW_TASK handoffs (Maps) may leave the host task hidden. Only inspect
            // application-window package identity, using the existing visibility policy.
            val targetVisible = lease.targetPackage?.let {
                OverlayNavigation.legacyWindowVisibility(it, runCatching { service.windows }.getOrDefault(emptyList()))
            }
            val visible = if (lease.targetPackage == null) hostVisible else when {
                hostVisible == true || targetVisible == true -> true
                hostVisible == false && targetVisible == false -> false
                else -> null
            }
            // Missing roots during rotation are inconclusive. Do not expose a touch
            // interceptor until visibility is known or a result/host-resume clears it.
            if (visible != null) lease.visible = visible
        }
        if (removed) persist()
        if (removed || blocksActivation != oldBlocked) visibilityWatchers.toList().forEach { it.run() }
        return removed || blocksActivation != oldBlocked
    }

    private fun activity(context: Context): Activity? {
        var current = context
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Context, Boolean>())
        while (visited.add(current)) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }

    private fun bootCount(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun readState(context: Context) {
        val file = state ?: return
        try {
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return
            val bytes = file.openRead().use { input ->
                val buffer = ByteArray(16_385)
                var count = 0
                while (count < buffer.size) {
                    val read = input.read(buffer, count, buffer.size - count)
                    if (read < 0) break
                    count += read
                }
                buffer.copyOf(count)
            }
            require(bytes.size <= 16_384)
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            require(root.getInt("version") == 1 && root.getInt("boot") == bootCount(context))
            require(root.getLong("uptime") <= SystemClock.elapsedRealtime())
            val entries = root.getJSONArray("leases")
            require(entries.length() <= 16)
            for (index in 0 until entries.length()) {
                val item = entries.getJSONObject(index)
                val token = item.getString("token")
                val host = item.getString("host")
                val task = item.getInt("task")
                val target = item.optString("targetPackage").takeIf(String::isNotBlank)
                require(UUID.fromString(token).toString() == token && task >= 0 && host.length <= 512)
                require(android.content.ComponentName.unflattenFromString(host)?.packageName == context.packageName)
                require(target == null || (target.length <= 255 && packageNamePattern.matches(target)))
                leases[token] = Lease(token, task, host, targetPackage = target)
            }
        } catch (_: Exception) {
            leases.clear()
            file.delete()
        }
    }

    private fun persist() {
        val context = application ?: return
        val file = state ?: return
        if (leases.isEmpty()) { file.delete(); return }
        val root = JSONObject().put("version", 1).put("boot", bootCount(context))
            .put("uptime", SystemClock.elapsedRealtime()).put("leases", JSONArray().also { array ->
                leases.values.forEach { lease ->
                    val item = JSONObject().put("token", lease.token).put("task", lease.taskId).put("host", lease.host)
                    lease.targetPackage?.let { item.put("targetPackage", it) }
                    array.put(item)
                }
            })
        var stream: java.io.FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write(root.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            android.util.Log.w("ExternalActivityGuard", "Could not retain attachment window state", error)
        }
    }

    private fun notifyService() {
        RippleAccessibilityService.externalActivityChanged()
        visibilityWatchers.toList().forEach { it.run() }
    }

    /** Simulate process recreation without destroying durable state. */
    internal fun resetForTest() {
        callbacks?.let { application?.unregisterActivityLifecycleCallbacks(it) }
        leases.clear(); application = null; callbacks = null; state = null
    }
}
