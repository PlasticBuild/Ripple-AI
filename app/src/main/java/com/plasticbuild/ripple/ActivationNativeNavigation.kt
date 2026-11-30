package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityService
import android.graphics.Insets
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.ArrayDeque

/** Resolve real native buttons once on DOWN, so UP needs no reinjection or tree traversal. */
internal class ActivationNativeNavigation(
    private val windows: () -> List<AccessibilityWindowInfo>,
    private val now: () -> Long = SystemClock::uptimeMillis,
    private val clickNode: (AccessibilityNodeInfo) -> Boolean = { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) },
    private val releaseNode: (AccessibilityNodeInfo) -> Unit = { @Suppress("DEPRECATION") it.recycle() }
) {
    internal class Hit internal constructor(val bounds: Rect, val action: Int,
        private var node: AccessibilityNodeInfo?,
        private val click: (AccessibilityNodeInfo) -> Boolean,
        private val release: (AccessibilityNodeInfo) -> Unit) {
        fun contains(x: Float, y: Float) = x >= bounds.left && x < bounds.right && y >= bounds.top && y < bounds.bottom
        internal val retainedNode get()=node!=null
        /** A true native click is complete; never also send Home/Back/Recents. */
        fun activate(fallback:(Int)->Boolean): Route {
            if(node?.let { runCatching { click(it) }.getOrDefault(false) }==true)return Route("node-click",true)
            return Route("global-action",runCatching { fallback(action) }.getOrDefault(false))
        }
        internal fun close() {
            val retained=node ?: return
            node=null
            runCatching { release(retained) }
        }
    }
    internal data class Route(val name:String,val accepted:Boolean)
    internal data class TapTiming(val downUptimeMs:Long,val upEventUptimeMs:Long,val callbackUptimeMs:Long,
        val routeStartedUptimeMs:Long,val routeFinishedUptimeMs:Long,val route:String,val action:Int,val accepted:Boolean)

    private data class Geometry(val display: Int, val width: Int, val height: Int, val buttons: Insets)
    private var geometry: Geometry? = null
    private var readAt = Long.MIN_VALUE
    private var buttons: List<Hit> = emptyList()
    private val timings=ArrayDeque<TapTiming>()

    fun clear() { geometry = null; readAt = Long.MIN_VALUE; buttons.forEach(Hit::close);buttons = emptyList() }

    /** Bounded diagnostics contain only timing/action codes, never source app text. */
    internal fun recordTiming(timing:TapTiming) {
        if(!com.plasticbuild.ripple.BuildConfig.DEBUG)return
        synchronized(timings) {
            timings.addLast(timing)
            while(timings.size>32)timings.removeFirst()
        }
        android.util.Log.d("ActivationNativeTap","down=${timing.downUptimeMs} up=${timing.upEventUptimeMs} callback=${timing.callbackUptimeMs} routeStart=${timing.routeStartedUptimeMs} routeEnd=${timing.routeFinishedUptimeMs} route=${timing.route} action=${timing.action} accepted=${timing.accepted}")
    }
    internal fun recentTimings():List<TapTiming> = synchronized(timings) { timings.toList() }

    fun at(display: Int, width: Int, height: Int, manager: WindowManager?, x: Float, y: Float): Hit? {
        val insets = if (Build.VERSION.SDK_INT >= 30) runCatching {
            manager?.maximumWindowMetrics?.windowInsets?.let(ActivationNavigationInsets::buttonInsets)
        }.getOrNull() ?: Insets.NONE else Insets.NONE
        return at(display, width, height, insets, x, y)
    }

    internal fun at(display: Int, width: Int, height: Int, insets: Insets, x: Float, y: Float): Hit? {
        if (width <= 0 || height <= 0) return null
        val next = Geometry(display, width, height, insets)
        val time = now()
        if (next != geometry || time - readAt !in 0..CACHE_MS) {
            buttons.forEach(Hit::close)
            geometry = next; readAt = time
            buttons = read(next)
        }
        return buttons.firstOrNull { it.contains(x, y) }
    }

    private fun read(geometry: Geometry): List<Hit> {
        val found = mutableListOf<Hit>()
        var visited = 0
        runCatching { windows().take(12) }.getOrDefault(emptyList()).forEach { window ->
            if (Build.VERSION.SDK_INT >= 30 && window.displayId != geometry.display) return@forEach
            val root = runCatching { window.root }.getOrNull() ?: return@forEach
            try {
                val host = root.packageName?.toString() ?: return@forEach
                if (host !in TRUSTED_HOSTS) return@forEach
                fun visit(node: AccessibilityNodeInfo, depth: Int) {
                    if (depth > 20 || visited++ >= MAX_NODES) return
                    val bounds = Rect().also(node::getBoundsInScreen)
                    val action = action(node, host, bounds, geometry)
                    if (action != null && found.size<MAX_BUTTONS) {
                        @Suppress("DEPRECATION")
                        val retained=runCatching { AccessibilityNodeInfo.obtain(node) }.getOrNull()
                        found.add(Hit(Rect(bounds), action,retained,clickNode,releaseNode))
                    }
                    for (index in 0 until node.childCount.coerceAtMost(MAX_NODES)) {
                        if (visited >= MAX_NODES) break
                        val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                        try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
                    }
                }
                // An OEM window may disappear during a binder traversal.
                // An unresolved button follows ordinary tap forwarding instead.
                runCatching { visit(root, 0) }
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        return found
    }

    private fun action(node: AccessibilityNodeInfo, host: String, bounds: Rect, geometry: Geometry): Int? {
        if (node.packageName?.toString() != host || !node.isVisibleToUser || !node.isEnabled ||
            (!node.isClickable && !node.isFocusable) || bounds.isEmpty || bounds.left < 0 || bounds.top < 0 ||
            bounds.right > geometry.width || bounds.bottom > geometry.height) return null
        val id = node.viewIdResourceName
        val exact = when (id) {
            "$host:id/home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "$host:id/back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "$host:id/recent_apps" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> null
        }
        // SystemUI's exact navigation IDs are useful even when OEM tappable
        // insets are incorrect. Taskbar controls must additionally occupy the
        // real navigation strip, so launcher workspace controls cannot qualify.
        if (host == SYSTEM_UI) return exact
        val inStrip = geometry.buttons.let {
            (it.bottom > 0 && bounds.centerY() >= geometry.height - it.bottom) ||
                (it.left > 0 && bounds.centerX() < it.left) ||
                (it.right > 0 && bounds.centerX() >= geometry.width - it.right)
        }
        if (!inStrip) return null
        return exact ?: when (node.contentDescription?.toString()) {
            "Home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "Back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "Recent apps", "Recents", "Overview" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> null
        }
    }

    companion object {
        private const val CACHE_MS = 1_000L
        private const val MAX_NODES = 384
        private const val MAX_BUTTONS = 12
        private const val SYSTEM_UI = "com.android.systemui"
        private val TRUSTED_HOSTS = setOf(SYSTEM_UI, "com.google.android.apps.nexuslauncher", "com.android.launcher3")
    }
}
