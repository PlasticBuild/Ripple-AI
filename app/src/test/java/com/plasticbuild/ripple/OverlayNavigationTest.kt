package com.plasticbuild.ripple

import android.app.Activity
import android.app.ActivityManager
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.plasticbuild.ripple.MainActivity
import com.plasticbuild.ripple.OverlayActivity
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayNavigationTest {
    private class Capture : Activity() {
        var root = true
        var closing = false
        var removed = 0
        var finished = 0
        var moved = 0
        val order = mutableListOf<String>()
        override fun isTaskRoot() = root
        override fun getTaskId() = 41
        override fun isFinishing() = closing
        override fun finishAndRemoveTask() { removed++ }
        override fun finish() { finished++; order.add("finish") }
        override fun moveTaskToBack(nonRoot: Boolean): Boolean { assertTrue(nonRoot); moved++;order.add("back");return true }
    }
    class VisibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
    }
    @After fun resetNavigation() { OverlayNavigation.closed() }
    @Test fun closingCapturePreservesTheTaskOrderAfterFullScreenChildren() {
        val activity = Capture()
        OverlayNavigation.close(activity)
        assertEquals(0, activity.removed)
        assertEquals(1, activity.finished)
        assertEquals(listOf("finish"), activity.order)
        assertEquals(0, activity.moved)
    }
    @Test fun childActivityOnlyFinishesItself() {
        val activity = Capture().apply { root = false }
        OverlayNavigation.close(activity)
        assertEquals(0, activity.removed)
        assertEquals(1, activity.finished)
        assertEquals(0, activity.moved)
    }
    @Test fun duplicateCloseCannotRemoveAnythingElse() {
        val activity = Capture().apply { closing = true }
        OverlayNavigation.close(activity)
        assertEquals(0, activity.removed + activity.finished)
    }
    @Test fun captureIntentDoesNotRequestHomeOrClearTheSourceTask() {
        val app = RuntimeEnvironment.getApplication()
        val intent = OverlayNavigation.intent(app, true, "assistant")
        assertEquals(OverlayActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NO_USER_ACTION != 0)
        assertEquals(0, intent.flags and (Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_TASK_ON_HOME))
        assertTrue(intent.getBooleanExtra("EXTRA_SEARCH_MODE_OVERRIDE", false))
        assertEquals("assistant", intent.getStringExtra("triggered_by"))
    }
    @Test fun captureAndSettingsHaveDifferentTaskAffinities() {
        val app = RuntimeEnvironment.getApplication()
        val capture = app.packageManager.getActivityInfo(ComponentName(app, OverlayActivity::class.java), 0)
        val settings = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        assertNotEquals(settings.taskAffinity, capture.taskAffinity)
    }
    @Test fun gearOpensSettingsWithoutAccumulatingSettingsActivities() {
        val intent = MainActivity.settingsIntent(RuntimeEnvironment.getApplication())
        assertTrue(intent.getBooleanExtra("OPEN_SETTINGS", false))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertEquals(MainActivity::class.java.name, intent.component!!.className)
    }
    @Test fun overlayMenuGearExplicitlyOpensMainAppEvenIfSubmenuWasOpen() {
        val intent = MainActivity.homeIntent(RuntimeEnvironment.getApplication())
        assertTrue(intent.getBooleanExtra("OPEN_HOME", false))
        assertFalse(intent.getBooleanExtra("OPEN_SETTINGS", false))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }
    @Test fun activationIsBlockedThroughChildActivitiesAndForTheClosingGesture() {
        OverlayNavigation.opened()
        assertTrue(OverlayNavigation.blocksActivation())
        OverlayNavigation.closed()
        assertFalse(OverlayNavigation.captureOpen)
        assertTrue(OverlayNavigation.blocksActivation())
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(401, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(OverlayNavigation.blocksActivation())
    }
    @Test fun translationStaysInCaptureTaskInsteadOfBringingSettingsTaskForward() {
        val context = org.robolectric.Robolectric.buildActivity(Activity::class.java).setup().get()
        try {
            assertEquals(0, ScreenTranslator.translationIntent(context).flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            assertTrue(ScreenTranslator.translationIntent(RuntimeEnvironment.getApplication()).flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        } finally { context.finish() }
    }

    @Test fun homeReenablesActivationEvenThoughTheCaptureTaskStillExists() {
        val service = Robolectric.buildService(VisibilityService::class.java).create().get()
        val info = ActivityManager.RecentTaskInfo().apply {
            taskId = 41
            topActivity = ComponentName(service, OverlayActivity::class.java)
        }
        val task = ShadowAppTask.newInstance()
        Shadow.extract<ShadowAppTask>(task).setTaskInfo(info)
        shadowOf(service.getSystemService(ActivityManager::class.java)).setAppTasks(listOf(task))
        val capture = Capture()
        OverlayNavigation.opened(capture)
        ReflectionHelpers.setField(info, "isVisible", false)

        assertTrue(OverlayNavigation.refreshVisibility(service))
        assertTrue(OverlayNavigation.trackingVisibility)
        assertFalse(OverlayNavigation.captureOpen)
        assertTrue(OverlayNavigation.blocksActivation())
        shadowOf(Looper.getMainLooper()).idleFor(401, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(OverlayNavigation.blocksActivation())

        // Resuming the existing CTS root blocks immediately, without waiting for an event.
        OverlayNavigation.resumed(capture)
        assertTrue(OverlayNavigation.captureOpen)
        assertTrue(OverlayNavigation.blocksActivation())
    }

    @Test fun aVisiblePickerOrBrowserInTheCaptureTaskKeepsActivationBlocked() {
        val service = Robolectric.buildService(VisibilityService::class.java).create().get()
        val info = ActivityManager.RecentTaskInfo().apply {
            taskId = 41
            topActivity = ComponentName("com.example.browser", "com.example.browser.CustomTabActivity")
        }
        ReflectionHelpers.setField(info, "isVisible", true)
        val task = ShadowAppTask.newInstance()
        Shadow.extract<ShadowAppTask>(task).setTaskInfo(info)
        shadowOf(service.getSystemService(ActivityManager::class.java)).setAppTasks(listOf(task))
        OverlayNavigation.opened(Capture())

        assertFalse(OverlayNavigation.refreshVisibility(service))
        assertTrue(OverlayNavigation.captureOpen)
        assertTrue(OverlayNavigation.blocksActivation())
    }

    @Test fun closingAnOldCaptureCannotUnlockANewerOne() {
        val old = Capture()
        val current = Capture()
        OverlayNavigation.opened(old)
        OverlayNavigation.opened(current)
        OverlayNavigation.closed(old)
        assertTrue(OverlayNavigation.captureOpen)
        assertTrue(OverlayNavigation.trackingVisibility)
        OverlayNavigation.closed(current)
        assertFalse(OverlayNavigation.trackingVisibility)
    }

    @Test fun removedCaptureTaskCannotBlockRepeatedLaunches() {
        val service = Robolectric.buildService(VisibilityService::class.java).create().get()
        shadowOf(service.getSystemService(ActivityManager::class.java)).setAppTasks(emptyList())
        OverlayNavigation.opened(Capture().apply { closing = true })
        assertTrue(OverlayNavigation.refreshVisibility(service))
        assertFalse(OverlayNavigation.captureOpen)
        assertFalse(OverlayNavigation.trackingVisibility)
        shadowOf(Looper.getMainLooper()).idleFor(401, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(OverlayNavigation.blocksActivation())
        OverlayNavigation.opened(Capture())
        assertTrue(OverlayNavigation.captureOpen)
    }

    @Test @Config(sdk = [29, 31]) fun olderAndroidUsesVisibleApplicationWindowsWithoutContentScanning() {
        fun appWindow(packageName: String, type: Int = AccessibilityWindowInfo.TYPE_APPLICATION): AccessibilityWindowInfo {
            val root = AccessibilityNodeInfo.obtain().apply { this.packageName = packageName }
            return AccessibilityWindowInfo.obtain().also { window ->
                shadowOf(window).setType(type)
                shadowOf(window).setRoot(root)
            }
        }
        assertEquals(true, OverlayNavigation.legacyWindowVisibility("com.example.browser", listOf(appWindow("com.example.browser"))))
        assertEquals(false, OverlayNavigation.legacyWindowVisibility("com.example.browser", listOf(appWindow("com.example.launcher"))))
        assertNull(OverlayNavigation.legacyWindowVisibility("com.example.browser", emptyList()))
        assertNull(OverlayNavigation.legacyWindowVisibility("com.example.browser", listOf(appWindow("com.example.ime", AccessibilityWindowInfo.TYPE_INPUT_METHOD))))
    }

    @Test fun aMissingTransitionSnapshotCannotUnlockAChildActivity() {
        OverlayNavigation.opened()
        assertFalse(OverlayNavigation.updateTaskVisibility(null))
        assertTrue(OverlayNavigation.captureOpen)
        OverlayNavigation.closed()
        assertFalse(OverlayNavigation.updateTaskVisibility(true))
        assertFalse(OverlayNavigation.captureOpen)
    }
}
