package com.plasticbuild.ripple

import android.content.Intent
import com.plasticbuild.ripple.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeLauncherActionsTest {
    @Test fun publishedActionsOpenTheirIntendedScreenAndKeepCameraSeparateFromSending() {
        val app = RuntimeEnvironment.getApplication()
        val parser = app.resources.getXml(R.xml.ripple_shortcuts)
        val actions = mutableListOf<String>()
        parser.use {
            while (parser.next() != XmlPullParser.END_DOCUMENT) if (parser.eventType == XmlPullParser.START_TAG && parser.name == "intent") {
                val ns = "http://schemas.android.com/apk/res/android"
                val resource = parser.getAttributeResourceValue(ns, "targetPackage", 0)
                val targetPackage = if (resource != 0) app.getString(resource) else parser.getAttributeValue(ns, "targetPackage")
                assertEquals(app.packageName, targetPackage)
                assertEquals("com.plasticbuild.ripple.MainActivity", parser.getAttributeValue(ns, "targetClass"))
                actions += requireNotNull(parser.getAttributeValue(ns, "action"))
            }
        }
        assertEquals(setOf(HomeLauncherActions.ACTION_CAMERA, HomeLauncherActions.ACTION_SETTINGS,
            HomeLauncherActions.ACTION_CHAT, HomeLauncherActions.ACTION_SNAPSHOTS), actions.toSet())
        assertEquals(4, actions.size)
        assertEquals("chat", HomeLauncherActions.destination(Intent(HomeLauncherActions.ACTION_CAMERA)))
        assertEquals("chat", HomeLauncherActions.destination(Intent(HomeLauncherActions.ACTION_CHAT)))
        assertEquals("settings", HomeLauncherActions.destination(Intent(HomeLauncherActions.ACTION_SETTINGS)))
        assertEquals("snapshots", HomeLauncherActions.destination(Intent(HomeLauncherActions.ACTION_SNAPSHOTS)))
        assertNull(HomeLauncherActions.destination(Intent(Intent.ACTION_SEND)))
    }

    @Test fun cameraRequestIsConsumedOnceAndDoesNotTriggerFromAnotherLauncherAction() {
        HomeLauncherActions.consumePendingCamera("cleanup")
        assertNull(HomeLauncherActions.pendingCamera.value)
        HomeLauncherActions.destination(Intent(HomeLauncherActions.ACTION_SETTINGS))
        assertNull(HomeLauncherActions.pendingCamera.value)
        HomeLauncherActions.requestCamera("expected-chat")
        assertEquals("expected-chat", HomeLauncherActions.pendingCamera.value)
        assertTrue(HomeLauncherActions.consumePendingCamera("expected-chat"))
        assertNull(HomeLauncherActions.pendingCamera.value)
        assertFalse(HomeLauncherActions.consumePendingCamera("expected-chat"))
    }

    @Test fun replacementConversationCannotConsumeOrRetainAnOldCameraLaunch() {
        HomeLauncherActions.requestCamera("original-chat")
        assertFalse(HomeLauncherActions.consumePendingCamera("replacement-chat"))
        assertNull(HomeLauncherActions.pendingCamera.value)
        assertFalse(HomeLauncherActions.consumePendingCamera("original-chat"))
    }

    @Test fun aNewNavigationRequestCanCancelTheUnopenedCamera() {
        HomeLauncherActions.requestCamera("prepared-chat")
        HomeLauncherActions.cancelPendingCamera()
        assertFalse(HomeLauncherActions.consumePendingCamera("prepared-chat"))
        assertNull(HomeLauncherActions.pendingCamera.value)
    }
}
