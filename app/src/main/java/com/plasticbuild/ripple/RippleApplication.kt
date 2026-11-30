package com.plasticbuild.ripple

import android.app.Application
import android.webkit.WebView

class RippleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (getProcessName() != packageName) {
            return
        }
        // Debug builds only: allow chrome://inspect against app WebViews for QA.
        // Release behavior is unchanged (the platform default stays off).
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        // Capture fresh-install eligibility before bundled defaults create preference entries.
        FirstRunSetupPreferences.prepare(this)
        PublicReleaseDefaults.seedUnset(this)
        OnlinePrivacySettings.initialize(this)
        TransparentWindowBlurLifecycle.install(this)
        BatteryUsageTracker.initialize(this)
        BackgroundResponseWork.initialize(this)
    }
}
