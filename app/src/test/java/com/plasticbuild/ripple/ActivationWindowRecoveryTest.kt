package com.plasticbuild.ripple

import android.app.KeyguardManager
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/** Real window detach recovery, including while the main app stays in the background. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ActivationWindowRecoveryTest {
    @Test fun unexpectedDetachRecoversWithoutAnyAppOrScreenEventAndCancelsOldHold() {
        withService(deferAttach = false, connected = true) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            val first = service.activationViews().single()
            val gate = gates(service).getValue(first)
            val originalGeometry = geometry(first)
            var delayedCapture = 0
            gate.down(true); gate.whenHoldReady { gate.capture(true) { delayedCapture++ } }
            manager.removeViewImmediate(first)
            assertEquals("Recovery must not add inside removeView's callback", 1, added())
            shadowOf(Looper.getMainLooper()).idle()
            val replacement = service.activationViews().single()
            assertNotSame(first, replacement)
            assertTrue(replacement.isAttachedToWindow)
            assertTrue(replacement in gates(service))
            assertEquals(originalGeometry, geometry(replacement))
            shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
            assertEquals(2, added()); assertEquals(0, delayedCapture)
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun simultaneousDetachesCoalesceAndDoNotReplaceTheFreshWindowsAgain() {
        withService(deferAttach = false, connected = true, segmentCount = 2) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            val old = service.activationViews().toList()
            old.forEach(manager::removeViewImmediate)
            assertEquals(2, added())
            shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
            assertEquals(4, added())
            assertEquals(2, service.activationViews().size)
            assertTrue(service.activationViews().all { it.isAttachedToWindow && it !in old && it in gates(service) })
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun detachedWindowUsesBoundedRecoveryWhenTheFirstReplacementAddFails() {
        var failures = 0
        withService(deferAttach = false, connected = true, failActivationAdd = { if (failures > 0) { failures--; true } else false }) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            failures = 1
            manager.removeViewImmediate(service.activationViews().single())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(recovery(service).hasPendingRetry)
            assertTrue(service.activationViews().isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
            assertTrue(service.activationViews().single().isAttachedToWindow)
            assertEquals(3, added())
            // addView's traversal attaches after restore() checked the window.
            // The already scheduled 400ms check observes that successful attach.
            shadowOf(Looper.getMainLooper()).idleFor(280, TimeUnit.MILLISECONDS)
            assertEquals(3, added()); assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun rejectedReplacementStopsAfterTheExistingBoundedRetryWindow() {
        var reject = false
        val rejectedAt = mutableListOf<Long>()
        withService(deferAttach = false, connected = true, failActivationAdd = {
            if (reject) rejectedAt += SystemClock.uptimeMillis()
            reject
        }) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            reject = true
            manager.removeViewImmediate(service.activationViews().single())
            // Recovery begins in a posted callback, not inside removeView.
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, rejectedAt.size)
            shadowOf(Looper.getMainLooper()).idleFor(3_000, TimeUnit.MILLISECONDS)
            assertEquals(7, added()) // Original plus the six existing bounded recovery attempts.
            assertEquals(6, rejectedAt.size)
            assertTrue("All six attempts remain inside the original three-second window",
                rejectedAt.last() - rejectedAt.first() <= 3_000L)
            assertTrue(service.activationViews().isEmpty()); assertFalse(recovery(service).hasPendingRetry)
            shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
            assertEquals(7, added())
        }
    }

    @Test fun cancelledCapturedHoldStillRecoversIfItsOrdinaryRebuildFailsFirst() {
        var failures = 0
        withService(deferAttach = false, connected = true, failActivationAdd = { if (failures > 0) { failures--; true } else false }) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            val first = service.activationViews().single()
            val oldGate = gates(service).getValue(first)
            oldGate.down(true); oldGate.capture(true) {}
            ReflectionHelpers.setField(service, "pendingHeldGate", oldGate)
            failures = 1
            manager.removeViewImmediate(first)
            // Hold cancellation queued an ordinary rebuild before detach recovery.
            // That failed rebuild may empty overlayViews; it must not suppress recovery.
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
            assertFalse(oldGate.capturedHoldValid)
            assertNull(ReflectionHelpers.getField<ActivationCaptureGate?>(service, "pendingHeldGate"))
            assertTrue(service.activationViews().single().isAttachedToWindow)
            assertEquals(3, added())
            shadowOf(Looper.getMainLooper()).idleFor(280, TimeUnit.MILLISECONDS)
            assertEquals(3, added()); assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun replacementWaitingForFirstAttachIsRetainedUntilTheBoundedRetrySeesItAttach() {
        var deferReplacement = false
        withService(deferAttach = false, connected = true, deferActivationAttach = { deferReplacement }) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            deferReplacement = true
            manager.removeViewImmediate(service.activationViews().single())
            shadowOf(Looper.getMainLooper()).idle()
            val pending = service.activationViews().single()
            assertFalse(pending.isAttachedToWindow); assertTrue(pending in gates(service))
            shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
            assertSame(pending, service.activationViews().single()); assertEquals(2, added())
            requireNotNull(RuntimeEnvironment.getApplication().getSystemService(WindowManager::class.java))
                .addView(pending, pending.layoutParams)
            shadowOf(Looper.getMainLooper()).idleFor(280, TimeUnit.MILLISECONDS)
            assertSame(pending, service.activationViews().single()); assertTrue(pending.isAttachedToWindow)
            assertEquals(2, added()); assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun intentionalClearCancelsQueuedDetachRecoveryWithoutResurrectingWindows() {
        withService(deferAttach = false, connected = true) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            manager.removeViewImmediate(service.activationViews().single())
            ReflectionHelpers.callInstanceMethod<Unit>(service, "clearActivationWindows",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true))
            shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
            assertTrue(service.activationViews().isEmpty()); assertEquals(1, added())
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun screenOffAndUnbindCancelQueuedDetachRecovery() {
        for (screenOff in listOf(true, false)) {
            withService(deferAttach = false, connected = true) { service, manager, added ->
                service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
                manager.removeViewImmediate(service.activationViews().single())
                if (screenOff) {
                    shadowOf(service.getSystemService(PowerManager::class.java)).setIsInteractive(false)
                    service.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                } else service.onUnbind(Intent())
                shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
                assertEquals(1, added()); assertFalse(recovery(service).hasPendingRetry)
                assertTrue(service.activationViews().none { it.isAttachedToWindow })
            }
        }
    }

    @Test fun destructionCancelsQueuedDetachRecovery() {
        withService(deferAttach = false, connected = true) { service, manager, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            manager.removeViewImmediate(service.activationViews().single())
            service.onDestroy()
            shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
            assertEquals(1, added()); assertTrue(service.activationViews().isEmpty())
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun queuedRebuildAndExternalUpdatesAfterUnbindCannotRestoreTouchInterception() {
        withService(deferAttach = false, connected = true) { service, _, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            val old = service.activationViews().single()
            ReflectionHelpers.callInstanceMethod<Unit>(service, "scheduleOverlay")
            service.onUnbind(Intent())
            assertFalse(old.isAttachedToWindow); assertTrue(service.activationViews().isEmpty())
            RippleAccessibilityService.externalActivityChanged()
            RippleAccessibilityService.setSettingsVisible(service, false)
            shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
            assertTrue(service.activationViews().isEmpty()); assertEquals(1, added())
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun displayRebindingOwnsItsReplacementAndDoesNotStartDetachRecovery() {
        withService(deferAttach = false, connected = true) { service, _, added ->
            service.rebuildActivation(); shadowOf(Looper.getMainLooper()).idle()
            val displays = ActivationDisplays.connect(service)
            try {
                shadowOf(Looper.getMainLooper()).idleFor(60_000, TimeUnit.MILLISECONDS)
                assertEquals(1, added()); assertTrue(service.activationViews().isEmpty())
                assertFalse(recovery(service).hasPendingRetry)
            } finally { displays.close() }
        }
    }

    @Test fun ordinaryRebuildReplacesActuallyDetachedWindowWithUnchangedGeometry() {
        withService(deferAttach = false) { service, manager, added ->
            service.rebuildActivation()
            shadowOf(Looper.getMainLooper()).idle()
            val first = service.activationViews().single()
            val firstGate = gates(service).getValue(first)
            val originalBinding = first.tag
            val originalGeometry = geometry(first)
            assertTrue("The fixture must really attach, so removal invokes the production detach listener", first.isAttachedToWindow)
            firstGate.down(true)
            var delayedCapture = 0
            firstGate.whenHoldReady { firstGate.capture(true) { delayedCapture++ } }

            // Simulate the system removing a window while the service and saved
            // overlay configuration survive. Do not manually remove its gate.
            manager.removeViewImmediate(first)
            assertFalse(first.isAttachedToWindow)
            assertSame(first, service.activationViews().single())
            assertFalse("Actual detach must invalidate the old gate", first in gates(service))

            service.rebuildActivation()
            shadowOf(Looper.getMainLooper()).idle()
            val replacement = service.activationViews().single()
            assertNotSame(first, replacement)
            assertTrue(replacement.isAttachedToWindow)
            assertTrue(replacement in gates(service))
            assertEquals(originalBinding, replacement.tag)
            assertEquals(originalGeometry, geometry(replacement))
            assertEquals(2, added())
            shadowOf(Looper.getMainLooper()).idleFor(2_000, TimeUnit.MILLISECONDS)
            assertEquals("An interrupted old hold cannot launch after recovery", 0, delayedCapture)
        }
    }

    @Test fun ordinaryRebuildPreservesNewWindowWaitingForItsFirstAttach() {
        withService(deferAttach = true) { service, _, added ->
            service.rebuildActivation()
            val pending = service.activationViews().single()
            val pendingGate = gates(service).getValue(pending)
            val originalBinding = pending.tag
            assertFalse(pending.isAttachedToWindow)
            assertEquals(1, added())

            // A layout/attach can be delayed by Android. This is not a detached
            // stale window: its gate still belongs to this new activation view.
            repeat(3) { service.rebuildActivation() }
            assertSame(pending, service.activationViews().single())
            assertSame(pendingGate, gates(service).getValue(pending))
            assertEquals(originalBinding, pending.tag)
            assertEquals("Repeated rebuilds must not create more pending windows", 1, added())
        }
    }

    @Test fun ordinaryRebuildRetriesAfterActivationAddFailure() {
        var failures = 2
        withService(deferAttach = false, connected = true, failActivationAdd = {
            if (failures > 0) { failures--; true } else false
        }) { service, _, added ->
            service.rebuildActivation()
            assertTrue(service.activationViews().isEmpty())
            assertTrue(recovery(service).hasPendingRetry)
            shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
            assertTrue(service.activationViews().single().isAttachedToWindow)
            assertEquals(3, added())
            shadowOf(Looper.getMainLooper()).idleFor(280, TimeUnit.MILLISECONDS)
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    @Test fun ordinaryPreviewFailureCannotBeMaskedByAttachedActivationWindow() {
        var failures = 2
        withService(deferAttach = false, connected = true, failPreviewAdd = {
            if (failures > 0) { failures--; true } else false
        }) { service, _, _ ->
            SettingsSession.setPreview(service, true)
            service.rebuildActivation()
            assertEquals(1, service.activationViews().size)
            assertTrue(previews(service).isEmpty())
            assertTrue(recovery(service).hasPendingRetry)
            shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
            assertEquals(1, previews(service).size)
            assertTrue(service.activationViews().single().isAttachedToWindow)
            shadowOf(Looper.getMainLooper()).idleFor(280, TimeUnit.MILLISECONDS)
            assertTrue(previews(service).single().isAttachedToWindow)
            assertFalse(recovery(service).hasPendingRetry)
        }
    }

    private fun previews(service: RippleAccessibilityService): List<View> {
        val owner = ReflectionHelpers.getField<ActivationAreaPreviews>(service, "activationPreviews")
        return ReflectionHelpers.getField<MutableList<View>>(owner, "views")
    }

    private fun gates(service: RippleAccessibilityService) =
        ReflectionHelpers.getField<MutableMap<View, ActivationCaptureGate>>(service, "activationGates")

    private fun recovery(service: RippleAccessibilityService) =
        ReflectionHelpers.getField<ActivationWakeRecovery>(service, "wakeRecovery")

    private fun geometry(view: View) = (view.layoutParams as WindowManager.LayoutParams).let {
        listOf(it.width, it.height, it.x, it.y, it.flags)
    }

    private fun withService(deferAttach: Boolean, connected: Boolean = false, segmentCount: Int = 1,
                            failActivationAdd: () -> Boolean = { false },
                            failPreviewAdd: () -> Boolean = { false },
                            deferActivationAttach: () -> Boolean = { false },
                            test: (RippleAccessibilityService, WindowManager, () -> Int) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        app.getSharedPreferences("overlay_prefs", 0).edit().clear().commit()
        SettingsSession.setPreview(app, false)
        OverlayNavigation.closed()
        shadowOf(Looper.getMainLooper()).idleFor(401, TimeUnit.MILLISECONDS)
        val controller = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val service = controller.get()
        val realManager = requireNotNull(app.getSystemService(WindowManager::class.java))
        var activationAdds = 0
        var removing = false
        val manager = Proxy.newProxyInstance(WindowManager::class.java.classLoader,
            arrayOf(WindowManager::class.java)) { _, method, args ->
            when (method.name) {
                "addView" -> {
                    check(!removing) { "Recovery must not add a window inside a remove callback" }
                    val view = args!![0] as View
                    val params = args[1] as WindowManager.LayoutParams
                    val preview = params.title?.startsWith("Ripple activation area preview ") == true
                    if (preview && failPreviewAdd()) throw WindowManager.BadTokenException("Synthetic transient guide failure")
                    if (!preview && params.title != "Ripple navigation inset observer") {
                        activationAdds++
                        if (failActivationAdd()) throw WindowManager.BadTokenException("Synthetic transient window failure")
                    }
                    if (deferAttach || (!preview && params.title != "Ripple navigation inset observer" && deferActivationAttach()))
                        view.layoutParams = params else realManager.addView(view, params)
                    null
                }
                "updateViewLayout" -> {
                    if (deferAttach) (args!![0] as View).layoutParams = args[1] as WindowManager.LayoutParams
                    else realManager.updateViewLayout(args!![0] as View, args[1] as WindowManager.LayoutParams)
                    null
                }
                "removeView", "removeViewImmediate" -> {
                    val view = args!![0] as View
                    removing = true
                    try { if (view.isAttachedToWindow) realManager.removeViewImmediate(view) }
                    finally { removing = false }
                    null
                }
                else -> method.invoke(realManager, *(args ?: emptyArray()))
            }
        } as WindowManager
        ReflectionHelpers.setField(service, "windowManager", manager)
        val configuration = OverlayConfigurationManager(service)
        configuration.saveConfig(OverlayConfig(segments = List(segmentCount) { configuration.newSegment() }))
        ReflectionHelpers.setField(service, "configManager", configuration)
        ReflectionHelpers.setField(service, "accessibilityConnected", connected)
        try {
            assertFalse(ExternalActivityGuard.blocksActivation)
            test(service, manager) { activationAdds }
        } finally {
            if (!ReflectionHelpers.getField<Boolean>(service, "destroyed")) controller.destroy()
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
    }
}
