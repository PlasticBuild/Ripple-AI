package com.plasticbuild.ripple

import android.app.UiAutomation
import androidx.test.runner.AndroidJUnitRunner

/** Keep Ripple's required accessibility service active during full-app UI tests.
 * Compose may request UiAutomation without flags when it injects user gestures.
 * This runner exists only in the test APK; the regular runner remains unchanged.
 */
class RippleUsageRunner : AndroidJUnitRunner() {
    override fun getUiAutomation(): UiAutomation =
        super.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    override fun getUiAutomation(flags: Int): UiAutomation =
        super.getUiAutomation(flags or UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
}
