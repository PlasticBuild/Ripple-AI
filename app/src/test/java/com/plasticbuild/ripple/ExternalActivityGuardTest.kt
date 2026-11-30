package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.os.Bundle
import android.provider.Settings
import android.util.AtomicFile
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
// Use the shared host rename shim: Windows File.renameTo cannot replace the
// existing lease file, whereas Android's POSIX rename does. Keep real AtomicFile
// serialization/recovery and the persisted-target/restart assertions below.
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class ExternalActivityGuardTest {
    class Host : Activity() {
        var changing = false
        override fun getTaskId() = 41
        override fun isChangingConfigurations() = changing
    }
    class VisibilityService : AccessibilityService() {
        var visibleWindows = emptyList<AccessibilityWindowInfo>()
        override fun getWindows(): List<AccessibilityWindowInfo> = visibleWindows
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }
    private val app get() = RuntimeEnvironment.getApplication()
    private val record get() = File(app.noBackupFilesDir, "external-activity-leases.json")
    private lateinit var host: ActivityController<Host>
    private lateinit var service: VisibilityService
    @Before fun setup() {
        ExternalActivityGuard.resetForTest()
        AtomicFile(record).delete()
        host = Robolectric.buildActivity(Host::class.java).setup()
        service = Robolectric.buildService(VisibilityService::class.java).create().get()
    }
    @After fun cleanup() {
        ExternalActivityGuard.resetForTest()
        AtomicFile(record).delete()
        host.pause().stop().destroy()
    }
    private fun task(visible: Boolean, camera: Boolean = true): ActivityManager.RecentTaskInfo {
        val info = ActivityManager.RecentTaskInfo().apply {
            taskId = 41
            topActivity = if (camera) ComponentName("com.android.camera2", "com.android.camera.CaptureActivity") else host.get().componentName
        }
        ReflectionHelpers.setField(info, "isVisible", visible)
        val task = ShadowAppTask.newInstance()
        Shadow.extract<ShadowAppTask>(task).setTaskInfo(info)
        shadowOf(service.getSystemService(ActivityManager::class.java)).setAppTasks(listOf(task))
        return info
    }

    @Test fun beginBlocksBeforeLaunchAndCanceledResultReleasesIt() {
        val token = ExternalActivityGuard.begin(android.view.ContextThemeWrapper(host.get(), 0))
        assertTrue(ExternalActivityGuard.blocksActivation)
        assertTrue(ExternalActivityGuard.trackingVisibility)
        assertTrue(record.isFile)
        ExternalActivityGuard.finish(app, token)
        assertFalse(ExternalActivityGuard.blocksActivation)
        assertFalse(ExternalActivityGuard.trackingVisibility)
        assertFalse(record.exists())
    }

    @Test fun staleCallbackCannotUnlockANewerLauncherInTheSameTask() {
        val old = ExternalActivityGuard.begin(host.get())
        val current = ExternalActivityGuard.begin(host.get())
        ExternalActivityGuard.finish(app, old)
        ExternalActivityGuard.finish(app, null)
        assertTrue(ExternalActivityGuard.blocksActivation)
        ExternalActivityGuard.finish(app, current)
        assertFalse(ExternalActivityGuard.blocksActivation)
    }

    @Test fun homeRestoresActivationAndReturningToCameraSuppressesItAgain() {
        ExternalActivityGuard.begin(host.get())
        val info = task(true)
        assertFalse(ExternalActivityGuard.refreshVisibility(service))
        assertTrue(ExternalActivityGuard.blocksActivation)
        ReflectionHelpers.setField(info, "isVisible", false)
        assertTrue(ExternalActivityGuard.refreshVisibility(service))
        assertFalse(ExternalActivityGuard.blocksActivation)
        assertTrue(ExternalActivityGuard.trackingVisibility)
        ReflectionHelpers.setField(info, "isVisible", true)
        assertTrue(ExternalActivityGuard.refreshVisibility(service))
        assertTrue(ExternalActivityGuard.blocksActivation)
    }

    @Test fun processRestartKeepsCameraLeaseAndTheRestoredResultCanFinishIt() {
        val token = ExternalActivityGuard.begin(host.get())
        task(true)
        ExternalActivityGuard.resetForTest()
        ExternalActivityGuard.initialize(service)
        assertTrue(ExternalActivityGuard.trackingVisibility)
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        ExternalActivityGuard.finish(app, token)
        assertFalse(ExternalActivityGuard.trackingVisibility)
    }

    @Test fun recreationWhileCameraIsOpenKeepsLeaseUntilHostActuallyResumes() {
        ExternalActivityGuard.begin(host.get())
        host.get().changing = true
        val saved = Bundle()
        host.pause().saveInstanceState(saved).stop().destroy()
        assertTrue(ExternalActivityGuard.blocksActivation)
        host = Robolectric.buildActivity(Host::class.java).create(saved).start()
        assertTrue(ExternalActivityGuard.blocksActivation)
        host.resume()
        assertFalse(ExternalActivityGuard.trackingVisibility)
        assertFalse(record.exists())
    }

    @Test fun removedTaskClearsOrphanedLeaseInsteadOfDisablingActivationForever() {
        ExternalActivityGuard.begin(host.get())
        shadowOf(service.getSystemService(ActivityManager::class.java)).setAppTasks(emptyList())
        assertTrue(ExternalActivityGuard.refreshVisibility(service))
        assertFalse(ExternalActivityGuard.blocksActivation)
        assertFalse(ExternalActivityGuard.trackingVisibility)
        assertFalse(record.exists())
    }

    @Test fun rebootCannotReuseAnOldTaskLease() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 4)
        ExternalActivityGuard.begin(host.get())
        ExternalActivityGuard.resetForTest()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 5)
        ExternalActivityGuard.initialize(app)
        assertFalse(ExternalActivityGuard.trackingVisibility)
        assertFalse(record.exists())
    }

    @Test fun corruptOversizedStateFailsClosedWithoutUnboundedAllocation() {
        record.parentFile!!.mkdirs()
        record.writeText("x".repeat(17_000))
        ExternalActivityGuard.initialize(app)
        assertFalse(ExternalActivityGuard.trackingVisibility)
        assertFalse(record.exists())
    }

    @Test fun activityContextIsRequiredRatherThanCreatingAnUnownedLease() {
        assertThrows(IllegalStateException::class.java) { ExternalActivityGuard.begin(app) }
        assertFalse(ExternalActivityGuard.blocksActivation)
        assertFalse(record.exists())
    }

    private fun visiblePackage(name: String?) {
        service.visibleWindows = name?.let { packageName ->
            val root = AccessibilityNodeInfo.obtain().apply { this.packageName = packageName }
            listOf(AccessibilityWindowInfo.obtain().also {
                shadowOf(it).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                shadowOf(it).setRoot(root)
            })
        }.orEmpty()
    }

    @Test fun separateMapsTaskStaysGuardedAndHomeRestoresActivation() {
        ExternalActivityGuard.begin(host.get(), "app.vela")
        task(false)
        visiblePackage("app.vela")
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        visiblePackage("com.android.launcher")
        ExternalActivityGuard.refreshVisibility(service)
        assertFalse(ExternalActivityGuard.blocksActivation)
        assertTrue(ExternalActivityGuard.trackingVisibility)
        visiblePackage("app.vela")
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        host.pause().stop().start().resume()
        assertFalse(ExternalActivityGuard.trackingVisibility)
    }

    @Test fun missingWindowDuringMapsTransitionKeepsTheLeaseConservative() {
        val token = ExternalActivityGuard.begin(host.get(), "app.vela")
        task(false)
        visiblePackage(null)
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        ExternalActivityGuard.finish(app, token) // canceled or failed launch
        assertFalse(ExternalActivityGuard.trackingVisibility)
    }

    @Test fun separateMapsTargetSurvivesServiceRestartWithoutLosingHostOwnership() {
        val token = ExternalActivityGuard.begin(host.get(), "app.vela")
        task(false)
        ExternalActivityGuard.resetForTest()
        ExternalActivityGuard.initialize(service)
        visiblePackage("app.vela")
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        ExternalActivityGuard.finish(app, token)
        assertFalse(record.exists())
    }

    @Test fun malformedTargetCannotCreateALease() {
        assertThrows(IllegalArgumentException::class.java) { ExternalActivityGuard.begin(host.get(), "app.vela\nother") }
        assertFalse(ExternalActivityGuard.trackingVisibility)
    }

    @Test fun pdfNestedPickerRetargetsTheSameLeaseAndSurvivesMainProcessRestart() {
        val token = ExternalActivityGuard.begin(host.get(), app.packageName)
        task(false)
        assertTrue(ExternalActivityGuard.retarget(app, token, "com.android.documentsui"))
        val entry = org.json.JSONObject(record.readText()).getJSONArray("leases").getJSONObject(0)
        assertEquals(token, entry.getString("token"))
        assertEquals("com.android.documentsui", entry.getString("targetPackage"))
        ExternalActivityGuard.resetForTest()
        ExternalActivityGuard.initialize(service)
        visiblePackage("com.android.documentsui")
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        assertTrue(ExternalActivityGuard.retarget(app, token, app.packageName))
        visiblePackage(app.packageName)
        ExternalActivityGuard.refreshVisibility(service)
        assertTrue(ExternalActivityGuard.blocksActivation)
        ExternalActivityGuard.finish(app, token)
        assertFalse(record.exists())
    }

    @Test fun replacedOrMalformedPdfRetargetCannotChangeANewerLease() {
        val old = ExternalActivityGuard.begin(host.get(), app.packageName)
        val current = ExternalActivityGuard.begin(host.get(), "com.android.documentsui")
        val original = record.readBytes()
        assertFalse(ExternalActivityGuard.retarget(app, old, "com.android.chrome"))
        assertFalse(ExternalActivityGuard.retarget(app, current, "com.android.chrome\ninvalid"))
        assertArrayEquals(original, record.readBytes())
        ExternalActivityGuard.finish(app, old)
        assertTrue(ExternalActivityGuard.trackingVisibility)
        ExternalActivityGuard.finish(app, current)
        assertFalse(ExternalActivityGuard.trackingVisibility)
    }
}
