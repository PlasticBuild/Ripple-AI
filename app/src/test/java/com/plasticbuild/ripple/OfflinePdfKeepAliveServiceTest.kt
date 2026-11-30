package com.plasticbuild.ripple

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OfflinePdfKeepAliveServiceTest {
    @Test fun componentOnlyBrowserBindingWorksOnlyWhileAWorkspaceIsActive() {
        val controller = Robolectric.buildService(OfflinePdfKeepAliveService::class.java).create()
        val service = controller.get()
        val componentOnly = Intent(service, OfflinePdfKeepAliveService::class.java)
        assertNull(service.onBind(componentOnly))
        val token = OfflinePdfKeepAlive.begin("com.android.chrome")
        try {
            // Chromium intentionally drops all KEEP_ALIVE extras before binding this component.
            assertNotNull(service.onBind(componentOnly))
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(componentOnly, 0, 7))
        } finally { OfflinePdfKeepAlive.end(token); controller.destroy() }
        assertNull(service.onBind(componentOnly))
        OfflinePdfKeepAlive.end(token)
        assertNull(service.onBind(componentOnly))
    }
}
