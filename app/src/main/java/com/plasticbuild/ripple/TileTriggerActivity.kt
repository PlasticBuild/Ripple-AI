/*
 * Copyright (C) 2025 AKS-Labs
 */

package com.plasticbuild.ripple

import android.app.Activity
import android.os.Build
import android.os.Bundle

/**
 * A transparent activity launched from the Quick Settings tile.
 * TileService requests shade collapse; capture must also wait for our real window focus.
 */
class TileTriggerActivity : Activity() {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val windowHandoff = TileCaptureWindowHandoff(android.os.SystemClock::uptimeMillis)
    private var resumed = false
    private var captureRequest: CaptureTriggerRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Hide from recents and UI
        // Theme is set in manifest (Translucent/Transparent)
        
        // Disable window animations for this activity
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        
        android.util.Log.d("RippleTile", "TileTriggerActivity started")
        
        captureRequest = CaptureTriggerRequest(handler,
            foreground = { resumed && !isFinishing && !isDestroyed &&
                windowHandoff.ready(window.decorView.hasWindowFocus()) },
            attempt = { owner, complete -> RippleAccessibilityService.triggerCapture(owner, complete) },
            cancelCapture = { RippleAccessibilityService.cancelTriggeredCapture(it) },
            completed = { outcome ->
                if (!isFinishing && !isDestroyed) {
                    when (outcome) {
                        CaptureTriggerOutcome.OPENED -> Unit
                        CaptureTriggerOutcome.BUSY -> android.widget.Toast.makeText(this,
                            "Circle to Search is already opening or in use.", android.widget.Toast.LENGTH_SHORT).show()
                        CaptureTriggerOutcome.FAILED, CaptureTriggerOutcome.UNAVAILABLE -> android.widget.Toast.makeText(this,
                            "Circle to Search couldn't start. Check that Ripple accessibility is enabled, then try again.",
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                    finish()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
                    } else {
                        @Suppress("DEPRECATION")
                        overridePendingTransition(0, 0)
                    }
                }
            })
    }

    override fun onResume() {
        super.onResume(); resumed = true
        windowHandoff.onFocus(window.decorView.hasWindowFocus())
        captureRequest?.start()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowHandoff.onFocus(resumed && hasFocus)
    }
    override fun onPause() { resumed = false; windowHandoff.reset(); super.onPause() }
    override fun onStop() {
        // Leaving this transparent launcher must not trigger a capture later in another app.
        captureRequest?.close()
        if (!isFinishing) finish()
        super.onStop()
    }
    override fun onDestroy() { captureRequest?.close(); captureRequest = null; super.onDestroy() }
}
