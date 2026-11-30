package com.plasticbuild.ripple

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import org.json.JSONObject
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
import org.robolectric.annotation.LooperMode
import org.robolectric.android.controller.ServiceController
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantPdfJobKeepAliveServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ServiceController<AssistantPdfJobKeepAliveService>>()
    private val tickets = mutableListOf<AssistantPdfJobs.Ticket>()
    @Before fun reset() {
        ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", null)
        ReflectionHelpers.setStaticField(AssistantPdfJobKeepAliveService::class.java, "active", null)
        ReflectionHelpers.setStaticField(AssistantPdfJobKeepAliveService::class.java, "current", null)
        shadowOf(app).clearStartedServices()
    }
    @After fun cleanup() {
        tickets.forEach { AssistantPdfJobKeepAliveService.end(app, it.id) }
        controllers.reversed().forEach { it.destroy() }
        tickets.forEach { it.retire() }
        ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", null)
        ReflectionHelpers.setStaticField(AssistantPdfJobKeepAliveService::class.java, "active", null)
        ReflectionHelpers.setStaticField(AssistantPdfJobKeepAliveService::class.java, "current", null)
    }
    private fun ticket() = AssistantPdfJobs.Ticket("synthetic-service", JSONObject(),
        listOf(AssistantPdfJobServer.Input("input.txt", "text/plain", "owned input".toByteArray())), {})
        .also { tickets += it; ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", it) }
    private fun service() = Robolectric.buildService(AssistantPdfJobKeepAliveService::class.java).create().also(controllers::add)
    private fun begin(work: AssistantPdfJobs.Ticket, ready: () -> Unit = {}, failed: (String) -> Unit = {}): Intent {
        AssistantPdfJobKeepAliveService.begin(app, work.id, ready, failed)
        return requireNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun noActiveWorkIsUnboundNonStickyAndStopsWithoutNotification() {
        val controller = service(); val service = controller.get()
        assertNull(service.onBind(Intent(app, AssistantPdfJobKeepAliveService::class.java)))
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(shadowOf(service).lastForegroundNotification)
    }

    @Test fun visibleShortServiceAcknowledgesReadyOnceAndRefusesCompetingOwner() {
        val work = ticket(); var ready = 0; val failures = mutableListOf<String>()
        val start = begin(work, { ready++ }, failures::add)
        assertEquals(0, ready)
        val controller = service(); val service = controller.get()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(start, 0, 2))
        assertEquals(1, ready)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE, service.foregroundServiceType)
        assertEquals("Ripple is working on your document", shadowOf(service).lastForegroundNotification.extras.getCharSequence("android.title"))
        service.onStartCommand(start, 0, 3)
        assertEquals(1, ready)
        var competitorRejected = false
        AssistantPdfJobKeepAliveService.begin(app, "other-job", { fail("Competing owner became ready") }, { competitorRejected = true })
        assertTrue(competitorRejected)
        assertTrue(failures.isEmpty())
        assertFalse(work.result.isCompleted)
    }

    @Test fun notificationCancelIsScopedAndStopsOwnedWorkExactlyOnce() {
        val work = ticket(); val failures = mutableListOf<String>()
        val start = begin(work, failed = failures::add)
        val controller = service(); val service = controller.get(); service.onStartCommand(start, 0, 1)
        val action = shadowOf(service).lastForegroundNotification.actions.single()
        assertEquals("Cancel", action.title)
        val cancel = shadowOf(action.actionIntent).savedIntent
        assertEquals(work.id, cancel.getStringExtra(AssistantPdfJobs.EXTRA_ID))
        service.onStartCommand(Intent(cancel).putExtra(AssistantPdfJobs.EXTRA_ID, "stale-job"), 0, 2)
        assertFalse(work.result.isCompleted)
        assertFalse(shadowOf(service).isStoppedBySelf)
        service.onStartCommand(cancel, 0, 3)
        assertTrue(work.result.isCancelled)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
        service.onTimeout(3); service.onTimeout(3, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        assertEquals(1, failures.size)
    }

    @Test fun finiteDeadlineCancelsBeforeAndroidShortServiceLimit() {
        val work = ticket(); val failures = mutableListOf<String>()
        val start = begin(work, failed = failures::add)
        val controller = service(); val service = controller.get(); service.onStartCommand(start, 0, 1)
        assertTrue(AssistantPdfJobKeepAliveService.LIMIT_MILLIS < 180_000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AssistantPdfJobKeepAliveService.LIMIT_MILLIS - 1))
        assertFalse(work.result.isCompleted)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        assertTrue(work.result.isCancelled)
        assertEquals(1, failures.size)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun normalCloseAndStaleEndCannotCancelVerifiedReturn() {
        val work = ticket(); val failures = mutableListOf<String>()
        val start = begin(work, failed = failures::add)
        val controller = service(); val service = controller.get(); service.onStartCommand(start, 0, 1)
        AssistantPdfJobKeepAliveService.end(app, "stale-job")
        assertFalse(shadowOf(service).isStoppedBySelf)
        AssistantPdfJobKeepAliveService.end(app, work.id)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(work.result.isCompleted)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180_000))
        assertFalse(work.result.isCompleted)
        assertTrue(failures.isEmpty())
    }

    @Test fun unexpectedDestroyCancelsBothStartingAndStartedOwner() {
        for (started in listOf(false, true)) {
            val work = ticket(); val failures = mutableListOf<String>()
            val start = begin(work, failed = failures::add)
            val controller = service()
            if (started) controller.get().onStartCommand(start, 0, 1)
            controller.destroy(); controllers.remove(controller)
            assertTrue(work.result.isCancelled)
            assertEquals(1, failures.size)
        }
    }

    @Test @Config(sdk = [29]) fun minimumSdk29StartsVisibleFiniteServiceWithoutNewerTypeCall() {
        val work = ticket(); var ready = false
        val start = begin(work, { ready = true })
        val controller = service(); val service = controller.get()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(start, 0, 1))
        assertTrue(ready)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        AssistantPdfJobKeepAliveService.end(app, work.id)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(work.result.isCompleted)
    }
}
