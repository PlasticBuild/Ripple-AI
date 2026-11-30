package com.plasticbuild.ripple

import android.view.MotionEvent
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap

/** Debug-only, main-thread attribution. No page text, URLs, files, prompts or permission state. */
internal object BraveCaptureTouchTrace {
    private class Attempt(val action: String, val x: Float, val y: Float) {
        var dispatchDown: Boolean? = null
        var dispatchUp: Boolean? = null
        var handlerDown: Boolean? = null
        var handlerUp: Boolean? = null
        var downTime: Long? = null
        var upTime: Long? = null
    }
    private class Trace {
        val attempts = mutableListOf<Attempt>()
        var discoveries = 0
        var verifications = 0
        var lastDiscovery = "none"
    }
    private val traces = WeakHashMap<WebView, Trace>()
    fun start(view: WebView) { if (BuildConfig.DEBUG) traces[view] = Trace() }
    fun discovered(view: WebView, action: String) { traces[view]?.let {
        it.discoveries = (it.discoveries + 1).coerceAtMost(1000)
        it.lastDiscovery = if (action in setOf("wait", "blocked", "metrics_notice", "add", "ask")) action else "unknown"
    } }
    fun verified(view: WebView, action: String, x: Float, y: Float) { traces[view]?.let {
        it.verifications = (it.verifications + 1).coerceAtMost(1000)
        if (it.attempts.size < 5) it.attempts += Attempt(action, x, y)
    } }
    fun handled(view: WebView, event: MotionEvent, accepted: Boolean) { traces[view]?.attempts?.lastOrNull()?.let {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> it.handlerDown = accepted
            MotionEvent.ACTION_UP -> it.handlerUp = accepted
        }
    } }
    fun dispatched(view: WebView, event: MotionEvent, accepted: Boolean) { traces[view]?.attempts?.lastOrNull()?.let {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { it.dispatchDown = accepted; it.downTime = event.eventTime }
            MotionEvent.ACTION_UP -> { it.dispatchUp = accepted; it.upTime = event.eventTime }
        }
    } }
    fun snapshot(view: WebView): JSONObject? = traces[view]?.let { trace ->
        JSONObject().put("discoveries", trace.discoveries).put("verifications", trace.verifications)
            .put("lastDiscovery", trace.lastDiscovery).put("attempts", JSONArray().apply {
                trace.attempts.forEach { attempt -> put(JSONObject().put("action", attempt.action)
                    .put("x", attempt.x).put("y", attempt.y)
                    .put("dispatchDown", attempt.dispatchDown ?: JSONObject.NULL)
                    .put("dispatchUp", attempt.dispatchUp ?: JSONObject.NULL)
                    .put("handlerDown", attempt.handlerDown ?: JSONObject.NULL)
                    .put("handlerUp", attempt.handlerUp ?: JSONObject.NULL)
                    .put("downTime", attempt.downTime ?: JSONObject.NULL)
                    .put("upTime", attempt.upTime ?: JSONObject.NULL)) }
            })
    }
}
