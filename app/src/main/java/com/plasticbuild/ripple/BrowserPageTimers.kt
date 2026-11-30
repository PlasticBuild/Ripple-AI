package com.plasticbuild.ripple

import android.webkit.WebView
import java.util.WeakHashMap

/** WebView timers are process-wide: a paused window must not suspend another window's approved read. */
internal object BrowserPageTimers {
    private val owners = WeakHashMap<WebView, Boolean>()

    fun setRunning(view: WebView, running: Boolean) {
        owners[view] = running
        if (running) { view.onResume(); view.resumeTimers() }
        else {
            view.onPause()
            if (owners.values.none { it }) view.pauseTimers()
        }
    }

    fun release(view: WebView) {
        owners.remove(view)
        view.onPause()
        if (owners.values.none { it }) view.pauseTimers()
    }
}
