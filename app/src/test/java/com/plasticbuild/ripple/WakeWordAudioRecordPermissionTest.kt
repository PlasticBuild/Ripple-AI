package com.plasticbuild.ripple

import android.Manifest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WakeWordAudioRecordPermissionTest {
    @Test fun deniedPermissionFailsBeforeCreatingOrStartingAMicrophone() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val mic = WakeWordAudioRecord(app)
        try {
            assertThrows(SecurityException::class.java) { mic.start() }
            assertEquals(0, mic.read(ShortArray(WakeWordPolicy.FRAME_SAMPLES)))
        } finally { mic.close(); mic.close() }
    }

    @Test fun permissionRevokedAfterServiceEligibilityIsCheckedCannotStartCapture() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        assertTrue(WakeWordRuntime.microphoneAllowed(app))
        val mic = WakeWordAudioRecord(app)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        try {
            assertThrows(SecurityException::class.java) { mic.start() }
            assertEquals(0, mic.read(ShortArray(WakeWordPolicy.FRAME_SAMPLES)))
        } finally { mic.close() }
    }
}
