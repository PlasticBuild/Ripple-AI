package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/** Authentication cue only. Never displays or captures private screen/chat content. */
class WakeWordUnlockActivity : Activity() {
    companion object {
        fun intent(context: Context) = Intent(context, WakeWordUnlockActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val timeout = Runnable { WakeWordRuntime.cancelLockedWake(); finish() }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        handler.postDelayed(timeout, 30_000L)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContentView(TextView(this).apply {
            text = "Hey Ripple heard\nUnlock to talk to your assistant"
            gravity = Gravity.CENTER; textSize = 20f
            setTextColor(ThemeSupport.text(context))
            setBackground(ThemeSupport.glassDrawable(context))
        })
        getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { WakeWordRuntime.resumeAfterUnlockCue(); finish() }
                override fun onDismissCancelled() { WakeWordRuntime.cancelLockedWake(); finish() }
                override fun onDismissError() { finish() }
            })
    }
    override fun onDestroy() { handler.removeCallbacks(timeout); super.onDestroy() }
    override fun onResume() {
        super.onResume()
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false) {
            WakeWordRuntime.resumeAfterUnlockCue(); finish()
        }
    }
}
