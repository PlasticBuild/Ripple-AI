package com.plasticbuild.ripple

import android.app.Notification
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WakeWordNotificationTest {
    @Test fun dismissalHasNoStopActionAndQuietNotificationDoesNotContainLiveStatus() {
        val controller = Robolectric.buildService(WakeWordService::class.java).create()
        try {
            val service = controller.get()
            WakeWordPreferences.setBackground(service, true)
            val notification = service.notification()
            assertNull(notification.deleteIntent)
            assertEquals("On-device microphone service", notification.extras.getString(Notification.EXTRA_TEXT))
            assertFalse(notification.extras.getString(Notification.EXTRA_TEXT)!!.contains("Listening"))
            assertEquals("Stop listening", notification.actions.single().title.toString())
            assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(Notification.PRIORITY_LOW, notification.priority)
            assertTrue(WakeWordPreferences.background(service))
        } finally {
            WakeWordPreferences.disable(RuntimeEnvironment.getApplication())
            controller.destroy()
        }
    }
}
