package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/** Real Activity/service callbacks and live response ownership, without inference or wall-clock waits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class Build60ChatResponseServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ServiceController<ChatResponseService>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var host: ActivityController<Activity>
    private var hostVisible = false

    private data class PendingResponse(
        val entered: CompletableDeferred<BackgroundResponsePermit>,
        val release: CompletableDeferred<Unit>,
        val finished: CompletableDeferred<Result<Unit>>,
        val job: Job,
    )

    @Before fun reset() {
        BackgroundResponseWork.cancelAll("Response service fixture reset")
        shadowOf(Looper.getMainLooper()).idle()
        check(app.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(BackgroundResponseSettings.KEY, true).commit())
        BackgroundResponseWork.initialize(app)
        host = Robolectric.buildActivity(Activity::class.java).setup()
        hostVisible = true
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(app).clearStartedServices()
    }

    @After fun cleanup() {
        BackgroundResponseWork.cancelAll("Response service fixture finished")
        scope.cancel()
        if (hostVisible) host.pause().stop()
        host.destroy()
        controllers.reversed().forEach { it.destroy() }
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(app).clearStartedServices()
    }

    private fun service() = Robolectric.buildService(ChatResponseService::class.java).create()
        .also(controllers::add)
    private fun start() = Intent(app, ChatResponseService::class.java)
    private fun background() { if (hostVisible) { host.pause().stop(); hostVisible = false } }
    private fun resumeHost() {
        if (!hostVisible) {
            // API 35 performRestart(true) clears mStopped and dispatches onStart itself.
            host.restart().resume(); hostVisible = true
        }
    }
    private fun foreground() {
        resumeHost()
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun advance(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    private fun protectionStart(): Intent = checkNotNull(shadowOf(app).nextStartedService)
    private fun protectedService(): ServiceController<ChatResponseService> = service().also {
        it.get().onStartCommand(protectionStart(), 0, 1)
    }
    private fun destroy(controller: ServiceController<ChatResponseService>) {
        controllers.remove(controller); controller.destroy()
    }
    private fun response(owner: LocalInferenceConversationOwner? = null): PendingResponse {
        val entered = CompletableDeferred<BackgroundResponsePermit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Result<Unit>>()
        val job = scope.launch(context = owner ?: kotlin.coroutines.EmptyCoroutineContext, start = CoroutineStart.UNDISPATCHED) {
            finished.complete(runCatching {
                BackgroundResponseWork.run(app) {
                    entered.complete(checkNotNull(currentCoroutineContext()[BackgroundResponsePermit]))
                    release.await()
                }
            })
        }
        return PendingResponse(entered, release, finished, job)
    }

    @Test fun optedInForegroundResponseOutlivesTheBackgroundLimitWithoutStartingAShortService() {
        val pending = response()
        assertTrue(pending.entered.isCompleted)
        assertTrue(pending.entered.getCompleted().active())
        assertNull(shadowOf(app).nextStartedService)
        advance(BackgroundResponseWork.LIMIT_MILLIS * 3)
        assertFalse(pending.finished.isCompleted)
        assertTrue(pending.entered.getCompleted().active())
        pending.release.complete(Unit)
        assertTrue(pending.finished.getCompleted().isSuccess)
        assertFalse(pending.entered.getCompleted().active())
    }

    @Test fun lastHostPauseProtectsAcceptedWorkBeforeStopWithoutReissuingIt() {
        val pending = response()
        host.pause() // Android still considers this Activity STARTED during the handoff.
        val command = protectionStart()
        val protection = service()
        protection.get().onStartCommand(command, 0, 1)
        assertTrue(pending.entered.getCompleted().active())
        assertFalse(pending.finished.isCompleted)
        assertEquals(ChatResponseService.NOTICE, shadowOf(protection.get()).lastForegroundNotificationId)
        host.stop(); hostVisible = false
        assertNull("The same pause-to-stop transition starts protection only once", shadowOf(app).nextStartedService)
        pending.release.complete(Unit)
        assertTrue(pending.finished.getCompleted().isSuccess)
    }

    @Test fun returningFromPauseWithoutStopRetiresProtectionAndKeepsTheExactAcceptedResponse() {
        val pending = response()
        host.pause()
        val protection = protectedService()
        advance(30_000)
        host.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(protection.get()).isStoppedBySelf)
        destroy(protection)
        assertTrue(pending.entered.getCompleted().active())
        assertFalse(pending.finished.isCompleted)
        assertNull(shadowOf(app).nextStartedService)
        pending.release.complete(Unit)
        assertTrue(pending.finished.getCompleted().isSuccess)
    }

    @Test fun taskRemovalDoesNotStopAnAlreadyProtectedResponseOrStartAReplacement() {
        val pending = response()
        background()
        val protection = protectedService()
        protection.get().onTaskRemoved(start())
        assertTrue(pending.entered.getCompleted().active())
        assertFalse(pending.finished.isCompleted)
        assertFalse(shadowOf(protection.get()).isStoppedBySelf)
        assertNull(shadowOf(app).nextStartedService)
        pending.release.complete(Unit)
        assertTrue(pending.finished.getCompleted().isSuccess)
        assertFalse(pending.entered.getCompleted().active())
    }

    @Test fun retainedResponseProofRequiresItsExactLiveConversationAndUnexpiredLease() {
        val exact = LocalInferenceConversationOwner()
        val other = LocalInferenceConversationOwner()
        assertFalse(BackgroundResponseWork.activeFor(exact))
        val pending = response(exact)
        assertTrue(pending.entered.isCompleted)
        assertTrue(BackgroundResponseWork.activeFor(exact))
        assertFalse(BackgroundResponseWork.activeFor(other))
        background(); protectedService()
        advance(BackgroundResponseWork.LIMIT_MILLIS)
        assertTrue(pending.finished.getCompleted().isFailure)
        assertFalse(BackgroundResponseWork.activeFor(exact))
        foreground()
        assertFalse("Returning cannot recreate the original accepted proof", BackgroundResponseWork.activeFor(exact))
    }

    @Test fun repeatedStoppedHostReturnsDispatchOneStartEachAndProtectTheSameResponseOnEveryExit() {
        val events = mutableListOf<String>()
        val observer = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { if (activity === host.get()) events += "start" }
            override fun onActivityStopped(activity: Activity) { if (activity === host.get()) events += "stop" }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(observer)
        val pending = response()
        try {
            repeat(3) {
                background()
                val protection = protectedService()
                assertEquals(ChatResponseService.NOTICE, shadowOf(protection.get()).lastForegroundNotificationId)
                assertTrue(pending.entered.getCompleted().active())
                foreground()
                assertTrue(shadowOf(protection.get()).isStoppedBySelf)
                destroy(protection)
                assertTrue(pending.entered.getCompleted().active())
                assertFalse(pending.finished.isCompleted)
                assertNull(shadowOf(app).nextStartedService)
            }
            assertEquals(List(3) { listOf("stop", "start") }.flatten(), events)
            pending.release.complete(Unit)
            assertTrue(pending.finished.getCompleted().isSuccess)
        } finally { app.unregisterActivityLifecycleCallbacks(observer) }
    }

    @Test fun anotherStartedRippleActivityKeepsTheResponseForegroundWhenItsOriginalHostStops() {
        val pending = response()
        val overlay = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            background()
            assertNull(shadowOf(app).nextStartedService)
            advance(BackgroundResponseWork.LIMIT_MILLIS * 2)
            assertTrue(pending.entered.getCompleted().active())
            assertFalse(pending.finished.isCompleted)
            overlay.pause().stop()
            protectedService()
            assertTrue(pending.entered.getCompleted().active())
            pending.release.complete(Unit)
            assertTrue(pending.finished.getCompleted().isSuccess)
        } finally { overlay.destroy() }
    }

    @Test fun actualBackgroundContinuationStaysValidDuringStartupAndExpiresAtItsFiniteBudget() {
        val pending = response()
        background()
        assertTrue(pending.entered.getCompleted().active())
        val service = protectedService().get()
        assertEquals(ChatResponseService.NOTICE, shadowOf(service).lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE, service.foregroundServiceType)
        assertTrue(ReflectionHelpers.getField<PowerManager.WakeLock>(service, "wakeLock").isHeld)
        advance(BackgroundResponseWork.LIMIT_MILLIS - 1)
        assertFalse(pending.finished.isCompleted)
        advance(1)
        assertTrue(pending.finished.getCompleted().isFailure)
        assertTrue(BackgroundResponseExit.reason(checkNotNull(pending.finished.getCompleted().exceptionOrNull())) != null)
        assertFalse(pending.entered.getCompleted().active())
        foreground()
        assertFalse(pending.entered.getCompleted().active())
    }

    @Test fun foregroundReturnRetiresProtectionWithoutCancellationAndNextExitUsesOnlyRemainingBudget() {
        val pending = response()
        background()
        val old = protectedService()
        advance(60_000)
        foreground()
        assertTrue(shadowOf(old.get()).isStoppedBySelf)
        assertTrue(shadowOf(old.get()).isForegroundStopped)
        destroy(old)
        advance(BackgroundResponseWork.LIMIT_MILLIS * 2)
        assertFalse(pending.finished.isCompleted)
        assertTrue(pending.entered.getCompleted().active())
        background()
        protectedService()
        advance(89_999)
        assertFalse(pending.finished.isCompleted)
        advance(1)
        assertTrue(pending.finished.getCompleted().isFailure)
        assertFalse(pending.entered.getCompleted().active())
    }

    @Test fun aDelayedExpiryCannotReviveWhenTheActivityReturnsFirst() {
        val pending = response()
        background()
        protectedService()
        // Advance the elapsed clock without delivering Handler callbacks, then return first.
        ShadowSystemClock.advanceBy(Duration.ofMillis(BackgroundResponseWork.LIMIT_MILLIS))
        assertFalse(pending.entered.getCompleted().active())
        foreground()
        assertTrue(pending.finished.getCompleted().isFailure)
        assertFalse(pending.entered.getCompleted().active())
    }

    @Test fun missingBackgroundServiceReadinessCancelsExistingWorkAndCannotCreateAReplacementLease() {
        val pending = response()
        background()
        assertTrue(pending.entered.getCompleted().active())
        advance(5_000)
        assertTrue(pending.finished.getCompleted().isFailure)
        foreground()
        assertFalse(pending.entered.getCompleted().active())
        assertFalse(BackgroundResponseWork.hasWork())
    }

    @Test fun newBackgroundWorkIsRejectedWithoutIssuingAnotherServiceStart() {
        background()
        shadowOf(app).clearStartedServices()
        val pending = response()
        assertFalse(pending.entered.isCompleted)
        assertTrue(pending.finished.getCompleted().isFailure)
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(BackgroundResponseWork.hasWork())
    }

    @Test fun staleServiceDestructionCannotCancelAFreshForegroundResponse() {
        val first = response()
        background()
        val old = protectedService()
        foreground()
        first.release.complete(Unit)
        assertTrue(first.finished.getCompleted().isSuccess)
        val fresh = response()
        destroy(old)
        assertFalse(fresh.finished.isCompleted)
        assertTrue(fresh.entered.getCompleted().active())
        fresh.release.complete(Unit)
        assertTrue(fresh.finished.getCompleted().isSuccess)
    }

    @Test fun lateForegroundServiceCommandPromotesThenRetiresWithoutCancellingVisibleWork() {
        val pending = response()
        background()
        val queued = protectionStart()
        foreground()
        val service = service().get()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(queued, 0, 1))
        assertEquals(ChatResponseService.NOTICE, shadowOf(service).lastForegroundNotificationId)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(pending.entered.getCompleted().active())
        assertFalse(pending.finished.isCompleted)
        pending.release.complete(Unit)
    }

    @Test fun anOldStartOrTimeoutCannotRetireTheNextBackgroundProtectionGeneration() {
        val pending = response()
        background()
        val oldCommand = protectionStart()
        val controller = service()
        val service = controller.get()
        service.onStartCommand(oldCommand, 0, 1)
        // Return and leave again before the queued foreground-stop callback is delivered.
        resumeHost()
        background()
        service.onStartCommand(protectionStart(), 0, 2)
        val adopted = checkNotNull(ReflectionHelpers.getField<Long?>(service, "session"))
        service.onStartCommand(oldCommand, 0, 1)
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        assertEquals(adopted, ReflectionHelpers.getField<Long?>(service, "session"))
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "retiring"))
        assertTrue(pending.entered.getCompleted().active())
        assertFalse(pending.finished.isCompleted)
        pending.release.complete(Unit)
    }

    @Test fun aRetiringServiceCannotAdoptWorkFromTheNextBackgroundInterval() {
        val pending = response()
        background()
        val old = protectedService()
        val oldOwner = checkNotNull(ReflectionHelpers.getField<Long?>(old.get(), "session"))
        foreground()
        assertTrue(ReflectionHelpers.getField<Boolean>(old.get(), "retiring"))
        background()
        val nextCommand = protectionStart()
        old.get().onStartCommand(nextCommand, 0, 2)
        assertTrue(ReflectionHelpers.getField<Boolean>(old.get(), "restartRequested"))
        assertEquals(oldOwner, ReflectionHelpers.getField<Long?>(old.get(), "session"))
        destroy(old)
        assertFalse(pending.finished.isCompleted)
        val fresh = protectedService().get()
        assertTrue(checkNotNull(ReflectionHelpers.getField<Long?>(fresh, "session")) > oldOwner)
        assertTrue(pending.entered.getCompleted().active())
        pending.release.complete(Unit)
        assertTrue(pending.finished.getCompleted().isSuccess)
    }

    @Test fun notificationStopIsNotPromotedAndStillCancelsTheOwnedResponse() {
        val pending = response()
        val service = service().get()
        val stop = start().setAction("com.plasticbuild.ripple.STOP_BACKGROUND_REPLY")
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stop, 0, 1))
        assertEquals(0, shadowOf(service).lastForegroundNotificationId)
        assertTrue(pending.finished.getCompleted().isFailure)
        assertFalse(pending.entered.getCompleted().active())
        assertFalse(BackgroundResponseWork.hasWork())
    }

    @Test fun aQueuedServiceStartPromotesWhenBackgroundRepliesWereTurnedOff() {
        check(app.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(BackgroundResponseSettings.KEY, false).commit())
        val service = service().get()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(start(), 0, 1))
        assertEquals(ChatResponseService.NOTICE, shadowOf(service).lastForegroundNotificationId)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(BackgroundResponseWork.hasWork())
    }

    @Test fun nestedProviderTimeoutRemainsItsOriginalFailureInForeground() {
        val finished = CompletableDeferred<Throwable?>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            finished.complete(runCatching {
                BackgroundResponseWork.run(app) { withTimeout(0) { error("No work admitted") } }
            }.exceptionOrNull())
        }
        val failure = checkNotNull(finished.getCompleted())
        assertTrue(failure is kotlinx.coroutines.TimeoutCancellationException)
        assertNull(BackgroundResponseExit.reason(failure))
        assertFalse(BackgroundResponseWork.hasWork())
    }
}
