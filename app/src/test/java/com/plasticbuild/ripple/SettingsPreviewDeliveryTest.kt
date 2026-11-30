package com.plasticbuild.ripple

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SettingsPreviewDeliveryTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        SettingsSession.setPreview(app, false)
        serviceField().set(null, null)
    }

    @After fun cleanup() = reset()

    @Test fun visibleRequestBeforeServiceBindingIsRetained() {
        assertNull(RippleAccessibilityService.instance)
        RippleAccessibilityService.setSettingsVisible(app, true)
        assertTrue(SettingsSession.preview())
        assertNull(RippleAccessibilityService.instance)
    }

    @Test fun leavingSettingsBeforeServiceBindingClearsPendingPreview() {
        assertNull(RippleAccessibilityService.instance)
        RippleAccessibilityService.setSettingsVisible(app, true)
        RippleAccessibilityService.setSettingsVisible(app, false)
        assertFalse(SettingsSession.preview())
    }

    private fun serviceField() = RippleAccessibilityService::class.java.getDeclaredField("instance")
        .apply { isAccessible = true }
}
