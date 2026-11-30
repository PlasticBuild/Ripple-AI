package com.plasticbuild.ripple

import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ColdCaptureLifecycleTest {
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    @After fun cleanup() { BitmapRepository.clear(); OverlayNavigation.closed() }

    @Test fun createdButUnconnectedAccessibilityInstanceCannotAcceptAScreenshotRequest() {
        val service = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        try {
            assertSame(service.get(), RippleAccessibilityService.instance)
            assertEquals(CaptureTriggerStatus.WAITING_FOR_SERVICE,
                RippleAccessibilityService.triggerCapture(Any()) { fail("Unbound service must not accept capture") })
            service.get().onUnbind(Intent())
            assertEquals(CaptureTriggerStatus.WAITING_FOR_SERVICE,
                RippleAccessibilityService.triggerCapture(Any()) { fail("Unbound stale instance must remain unavailable") })
        } finally { service.destroy() }
        assertNull(RippleAccessibilityService.instance)
    }

    @Test fun actualTileActivityWaitsBeyondHalfASecondThenReportsUnavailableWithoutAService() {
        assertNull(RippleAccessibilityService.instance)
        val controller = Robolectric.buildActivity(TileTriggerActivity::class.java).create().start().resume()
        try {
            advance(600); assertFalse(controller.get().isFinishing)
            advance(4_400); assertTrue(controller.get().isFinishing)
            assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("accessibility"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun aRejectedLateOverlayActivityCannotClearTheNewOwnersBitmapOrNavigationState() {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        BitmapRepository.setScreenshot(bitmap)
        OverlayNavigation.opened()
        val intent = Intent().putExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN, "retired-owner")
        val controller = Robolectric.buildActivity(OverlayActivity::class.java, intent).create()
        assertTrue(controller.get().isFinishing)
        controller.destroy()
        assertSame(bitmap, BitmapRepository.getScreenshot())
        assertTrue(OverlayNavigation.captureOpen)
        bitmap.recycle()
    }

    @Test fun actualServiceLaunchWithoutActivityAcknowledgementReleasesItsPreviewAndAllowsANewOwnedLaunch() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val controller = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val service = controller.get()
        val windowManager = requireNotNull(service.getSystemService(WindowManager::class.java))
        val config = OverlayConfigurationManager(service).also { it.saveConfig(OverlayConfig(segments = emptyList())) }
        ReflectionHelpers.setField(service, "windowManager", windowManager)
        ReflectionHelpers.setField(service, "configManager", config)
        ReflectionHelpers.setField(service, "accessibilityConnected", true)
        val first = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        try {
            // Model an already-painted held cover, without manufacturing screenshot success.
            val firstPreview = ActivationCapturePreview(service, windowManager)
            ReflectionHelpers.setField(service, "heldPreview", firstPreview)
            BitmapRepository.setScreenshot(first)
            OverlayNavigation.opened()
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val firstToken = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            advance(10_000) // Robolectric records the start but never creates an Activity: a silent denial.
            assertNull(BitmapRepository.getScreenshot())
            assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
            assertFalse(OverlayNavigation.captureOpen)
            assertFalse(RippleAccessibilityService.acknowledgeCaptureLaunch(firstToken))

            val secondPreview = ActivationCapturePreview(service, windowManager)
            ReflectionHelpers.setField(service, "heldPreview", secondPreview)
            BitmapRepository.setScreenshot(second)
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val secondToken = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            assertNotEquals(firstToken, secondToken)
            assertFalse(RippleAccessibilityService.acknowledgeCaptureLaunch(firstToken))
            assertTrue(RippleAccessibilityService.acknowledgeCaptureLaunch(secondToken))
            advance(60_000)
            assertSame(second, BitmapRepository.getScreenshot())
            assertSame(secondPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
            RippleAccessibilityService.dismissHeldPreview(firstToken)
            assertSame(secondPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
            RippleAccessibilityService.dismissHeldPreview(secondToken)
            assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
        } finally { controller.destroy(); first.recycle(); second.recycle() }
    }

    @Test fun staleTokenlessSnapshotDestructionPreservesTheReplacementBitmapPreviewManagerAndNavigation() {
        verifyStaleOwnerCannotClearReplacement(token = null, closeBeforeReplacement = false)
    }

    @Test fun staleTokenedCaptureDestructionPreservesTheReplacementCopyManagerAsWellAsItsBitmap() {
        verifyStaleOwnerCannotClearReplacement(token = "retired-token", closeBeforeReplacement = false)
    }

    @Test fun tokenlessLockedCloseCannotClearAReplacementThatArrivesBeforeDestruction() {
        verifyStaleOwnerCannotClearReplacement(token = null, closeBeforeReplacement = true)
    }

    @Test fun emptyTokenlessSnapshotCannotClaimOrLaterClearANewCapture() {
        BitmapRepository.clear()
        val controller = Robolectric.buildActivity(OverlayActivity::class.java, Intent()).create()
        assertTrue(controller.get().isFinishing)
        val replacement = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        try {
            BitmapRepository.setScreenshot(replacement)
            OverlayNavigation.opened()
            controller.destroy()
            assertSame(replacement, BitmapRepository.getScreenshot())
            assertTrue(OverlayNavigation.captureOpen)
        } finally { replacement.recycle() }
    }

    @Test fun stillLiveCaptureTokenCannotAcknowledgeResumeOrDestroyAnIndependentSnapshotReplacement() {
        val serviceController = connectedService()
        val service = serviceController.get()
        val windowManager = requireNotNull(service.getSystemService(WindowManager::class.java))
        val oldBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        val replacementManager = CopyTextOverlayManager(RuntimeEnvironment.getApplication(), replacement, localOnly = true)
        val oldPreview = ActivationCapturePreview(service, windowManager)
        val replacementPreview = ActivationCapturePreview(service, windowManager)
        try {
            ReflectionHelpers.setField(service, "heldPreview", oldPreview)
            BitmapRepository.setScreenshot(oldBitmap)
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val token = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            val launch = ReflectionHelpers.getField<CaptureLaunchAcknowledgement>(service, "captureLaunch")
            assertTrue(launch.owns(token))
            assertTrue(RippleAccessibilityService.ownsCaptureLaunch(token))
            assertTrue(RippleAccessibilityService.acknowledgeCaptureLaunch(token))

            // Avoid OCR/Compose in this ownership fixture: enter rejected creation,
            // then restore the old Activity's genuine still-live token/bitmap fields.
            val rejected = Intent().putExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN, "never-issued")
            val controller = Robolectric.buildActivity(OverlayActivity::class.java, rejected).create()
            val activity = controller.get()
            ReflectionHelpers.setField(activity, "ownsCapture", true)
            ReflectionHelpers.setField(activity, "captureLaunchToken", token)
            ReflectionHelpers.setField(activity, "ownedCaptureBitmap", oldBitmap)
            // SnapshotGallery replaces this repository independently of captureSequence.
            BitmapRepository.setScreenshot(replacement)
            RippleAccessibilityService.setCopyTextManager(replacementManager)
            ReflectionHelpers.setField(service, "heldPreview", replacementPreview)
            OverlayNavigation.opened()
            assertTrue("The regression requires a live old token, not a retired token", launch.owns(token))
            assertFalse(RippleAccessibilityService.ownsCaptureLaunch(token))
            assertFalse(RippleAccessibilityService.acknowledgeCaptureLaunch(token))
            RippleAccessibilityService.dismissHeldPreview(token)
            assertSame(replacementPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))

            // Reset only the rejected fixture's finish flag so actual onResume must
            // refuse stale ownership rather than return merely because it is finishing.
            ReflectionHelpers.setField(activity, "mFinished", false)
            assertFalse(activity.isFinishing)
            controller.start().resume()
            assertFalse(OverlayActivity.visible)
            controller.pause().stop()
            activity.finish()
            controller.destroy()
            assertSame(replacement, BitmapRepository.getScreenshot())
            assertSame(replacementManager, service.copyTextManager)
            assertSame(replacementPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
            assertTrue(OverlayNavigation.captureOpen)
            assertFalse("Finishing retires its exact old token without touching replacement state", launch.owns(token))

            advance(10_000)
            assertFalse(launch.owns(token))
            assertNull(ReflectionHelpers.getField<Bitmap?>(service, "launchCaptureBitmap"))
            assertSame(replacement, BitmapRepository.getScreenshot())
            assertSame(replacementManager, service.copyTextManager)
            assertSame(replacementPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
            assertTrue(OverlayNavigation.captureOpen)
        } finally {
            oldPreview.close(); replacementManager.release(); serviceController.destroy()
            oldBitmap.recycle(); replacement.recycle()
        }
    }

    @Test fun replacedBitmapDoesNotStrandTheExpiredLaunchCoverOrClearTheSnapshotOwner() {
        val controller = connectedService()
        val service = controller.get()
        val windowManager = requireNotNull(service.getSystemService(WindowManager::class.java))
        val oldBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        val manager = CopyTextOverlayManager(RuntimeEnvironment.getApplication(), replacement, localOnly = true)
        try {
            val preview = ActivationCapturePreview(service, windowManager)
            ReflectionHelpers.setField(service, "heldPreview", preview)
            BitmapRepository.setScreenshot(oldBitmap)
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val token = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            BitmapRepository.setScreenshot(replacement)
            RippleAccessibilityService.setCopyTextManager(manager)
            OverlayNavigation.opened()
            advance(10_000)
            assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
            assertNull(ReflectionHelpers.getField<Long?>(service, "launchCaptureId"))
            assertSame(replacement, BitmapRepository.getScreenshot())
            assertSame(manager, service.copyTextManager)
            assertTrue(OverlayNavigation.captureOpen)
            assertFalse(RippleAccessibilityService.acknowledgeCaptureLaunch(token))

            // No old preview remains to block another owned launch.
            ReflectionHelpers.setField(service, "heldPreview", ActivationCapturePreview(service, windowManager))
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val nextToken = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            assertTrue(RippleAccessibilityService.acknowledgeCaptureLaunch(nextToken))
        } finally {
            manager.release(); controller.destroy(); oldBitmap.recycle(); replacement.recycle()
        }
    }

    @Test fun lockedOwnedCaptureKeepsItsExactCoverUntilDestructionAfterClearingItsBitmap() {
        val serviceController = connectedService()
        val service = serviceController.get()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            val preview = ActivationCapturePreview(service, requireNotNull(service.getSystemService(WindowManager::class.java)))
            ReflectionHelpers.setField(service, "heldPreview", preview)
            BitmapRepository.setScreenshot(bitmap)
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val token = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            assertTrue(RippleAccessibilityService.acknowledgeCaptureLaunch(token))
            val rejected = Intent().putExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN, "never-issued")
            val controller = Robolectric.buildActivity(OverlayActivity::class.java, rejected).create()
            val activity = controller.get()
            ReflectionHelpers.setField(activity, "ownsCapture", true)
            ReflectionHelpers.setField(activity, "captureLaunchToken", token)
            ReflectionHelpers.setField(activity, "ownedCaptureBitmap", bitmap)
            activity.javaClass.getDeclaredMethod("closeLockedSession").apply { isAccessible = true }.invoke(activity)
            assertNull(BitmapRepository.getScreenshot())
            assertSame(preview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
            controller.destroy()
            assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
            assertNull(ReflectionHelpers.getField<Bitmap?>(service, "launchCaptureBitmap"))
            assertFalse(ReflectionHelpers.getField<CaptureLaunchAcknowledgement>(service, "captureLaunch").owns(token))
        } finally { serviceController.destroy(); bitmap.recycle() }
    }

    @Test fun tokenlessSnapshotClaimRetiresOnlyTheSupersededAcknowledgedLaunchAndCover() {
        val serviceController = connectedService()
        val service = serviceController.get()
        val oldBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        val manager = CopyTextOverlayManager(RuntimeEnvironment.getApplication(), replacement, localOnly = true)
        try {
            val preview = ActivationCapturePreview(service, requireNotNull(service.getSystemService(WindowManager::class.java)))
            ReflectionHelpers.setField(service, "heldPreview", preview)
            BitmapRepository.setScreenshot(oldBitmap)
            assertTrue(service.launchOverlay(captureAlreadyVisible = true))
            val token = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
            assertTrue(RippleAccessibilityService.acknowledgeCaptureLaunch(token))
            val launch = ReflectionHelpers.getField<CaptureLaunchAcknowledgement>(service, "captureLaunch")
            assertTrue(launch.owns(token))

            // Exercise the real lightweight claim used by tokenless onNewIntent;
            // skip only subsequent OCR/Compose loading in this synthetic fixture.
            val rejected = Intent().putExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN, "never-issued")
            val controller = Robolectric.buildActivity(OverlayActivity::class.java, rejected).create()
            BitmapRepository.setScreenshot(replacement)
            RippleAccessibilityService.setCopyTextManager(manager)
            OverlayNavigation.opened()
            val claimed = controller.get().javaClass.getDeclaredMethod("claimCapture", Intent::class.java)
                .apply { isAccessible = true }.invoke(controller.get(), Intent()) as Boolean
            assertTrue(claimed)
            assertFalse(launch.owns(token))
            assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
            assertNull(ReflectionHelpers.getField<Bitmap?>(service, "launchCaptureBitmap"))
            assertSame(replacement, BitmapRepository.getScreenshot())
            assertSame(manager, service.copyTextManager)
            assertTrue(OverlayNavigation.captureOpen)
            advance(60_000)
            assertSame(replacement, BitmapRepository.getScreenshot())
            assertSame(manager, service.copyTextManager)
            // Destruction now belongs to the newly claimed snapshot.
            controller.destroy()
        } finally {
            manager.release(); serviceController.destroy(); oldBitmap.recycle(); replacement.recycle()
        }
    }

    private fun connectedService(): org.robolectric.android.controller.ServiceController<RippleAccessibilityService> {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val controller = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "windowManager", requireNotNull(service.getSystemService(WindowManager::class.java)))
        ReflectionHelpers.setField(service, "configManager",
            OverlayConfigurationManager(service).also { it.saveConfig(OverlayConfig(segments = emptyList())) })
        ReflectionHelpers.setField(service, "accessibilityConnected", true)
        return controller
    }

    @Test fun interruptionUnbindAndDestructionRetireOnlyUnacknowledgedHeldLaunchesBeforeTimeout() {
        for (event in listOf("interrupt", "unbind", "destroy")) {
            val controller = connectedService()
            val service = controller.get()
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                val preview = ActivationCapturePreview(service, requireNotNull(service.getSystemService(WindowManager::class.java)))
                ReflectionHelpers.setField(service, "heldPreview", preview)
                BitmapRepository.setScreenshot(bitmap); OverlayNavigation.opened()
                assertTrue(service.launchOverlay(captureAlreadyVisible = true))
                val token = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                    .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
                assertTrue(ReflectionHelpers.getField<CaptureLaunchAcknowledgement>(service, "captureLaunch").awaitingAcknowledgement)
                when (event) {
                    "interrupt" -> service.onInterrupt()
                    "unbind" -> service.onUnbind(Intent())
                    else -> controller.destroy()
                }
                assertNull(BitmapRepository.getScreenshot()); assertFalse(OverlayNavigation.captureOpen)
                assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
                assertNull(ReflectionHelpers.getField<Bitmap?>(service, "launchCaptureBitmap"))
                assertFalse(RippleAccessibilityService.acknowledgeCaptureLaunch(token))
                advance(10_000)
                assertNull(BitmapRepository.getScreenshot()); assertFalse(OverlayNavigation.blocksActivation())
                if (event != "destroy") {
                    ReflectionHelpers.setField(service, "accessibilityConnected", true)
                    BitmapRepository.setScreenshot(bitmap)
                    ReflectionHelpers.setField(service, "heldPreview", ActivationCapturePreview(service,
                        requireNotNull(service.getSystemService(WindowManager::class.java))))
                    assertTrue("A later connected invocation can launch again", service.launchOverlay(captureAlreadyVisible = true))
                }
            } finally {
                if (!ReflectionHelpers.getField<Boolean>(service, "destroyed")) controller.destroy()
                BitmapRepository.clear(); OverlayNavigation.closed(); bitmap.recycle()
            }
        }
    }

    @Test fun interruptionAndUnbindKeepAcknowledgedCaptureButRetireItsExactUnreleasableCover() {
        for (unbind in listOf(false, true)) {
            val controller = connectedService()
            val service = controller.get()
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                ReflectionHelpers.setField(service, "heldPreview", ActivationCapturePreview(service,
                    requireNotNull(service.getSystemService(WindowManager::class.java))))
                BitmapRepository.setScreenshot(bitmap); OverlayNavigation.opened()
                assertTrue(service.launchOverlay(captureAlreadyVisible = true))
                val token = requireNotNull(requireNotNull(shadowOf(service).nextStartedActivity)
                    .getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN))
                assertTrue(RippleAccessibilityService.acknowledgeCaptureLaunch(token))
                assertFalse(ReflectionHelpers.getField<CaptureLaunchAcknowledgement>(service, "captureLaunch").awaitingAcknowledgement)
                if (unbind) service.onUnbind(Intent()) else service.onInterrupt()
                advance(10_000)
                assertSame(bitmap, BitmapRepository.getScreenshot()); assertTrue(OverlayNavigation.captureOpen)
                assertNull(ReflectionHelpers.getField<ActivationCapturePreview?>(service, "heldPreview"))
            } finally { controller.destroy(); BitmapRepository.clear(); OverlayNavigation.closed(); bitmap.recycle() }
        }
    }

    @Test fun interruptionAndUnbindCannotClearIndependentReplacementBitmapOrCover() {
        for (unbind in listOf(false, true)) {
            val controller = connectedService()
            val service = controller.get()
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val replacement = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
            try {
                val windowManager = requireNotNull(service.getSystemService(WindowManager::class.java))
                ReflectionHelpers.setField(service, "heldPreview", ActivationCapturePreview(service, windowManager))
                BitmapRepository.setScreenshot(bitmap); OverlayNavigation.opened()
                assertTrue(service.launchOverlay(captureAlreadyVisible = true))
                val replacementPreview = ActivationCapturePreview(service, windowManager)
                BitmapRepository.setScreenshot(replacement); OverlayNavigation.opened()
                ReflectionHelpers.setField(service, "heldPreview", replacementPreview)
                if (unbind) service.onUnbind(Intent()) else service.onInterrupt()
                advance(10_000)
                assertSame(replacement, BitmapRepository.getScreenshot()); assertTrue(OverlayNavigation.captureOpen)
                assertSame(replacementPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
                assertNull(ReflectionHelpers.getField<Bitmap?>(service, "launchCaptureBitmap"))
            } finally { controller.destroy(); BitmapRepository.clear(); OverlayNavigation.closed(); bitmap.recycle(); replacement.recycle() }
        }
    }

    private fun verifyStaleOwnerCannotClearReplacement(token: String?, closeBeforeReplacement: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val serviceController = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val service = serviceController.get()
        val oldBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val replacementBitmap = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        val replacementManager = CopyTextOverlayManager(app, replacementBitmap, localOnly = true)
        val replacementPreview = ActivationCapturePreview(service, requireNotNull(service.getSystemService(WindowManager::class.java)))
        // Enter only the lightweight rejected startup branch, then restore the exact old
        // owner's fields. This exercises real onDestroy/close without OCR or Compose work.
        val rejected = Intent().putExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN, "never-issued")
        val controller = Robolectric.buildActivity(OverlayActivity::class.java, rejected).create()
        val activity = controller.get()
        ReflectionHelpers.setField(activity, "ownsCapture", true)
        ReflectionHelpers.setField(activity, "captureLaunchToken", token)
        ReflectionHelpers.setField(activity, "ownedCaptureBitmap", oldBitmap)
        try {
            BitmapRepository.setScreenshot(oldBitmap)
            if (closeBeforeReplacement) {
                activity.javaClass.getDeclaredMethod("closeLockedSession").apply { isAccessible = true }.invoke(activity)
                assertNull(BitmapRepository.getScreenshot())
            }
            BitmapRepository.setScreenshot(replacementBitmap)
            RippleAccessibilityService.setCopyTextManager(replacementManager)
            ReflectionHelpers.setField(service, "heldPreview", replacementPreview)
            OverlayNavigation.opened()
            controller.destroy()
            assertSame(replacementBitmap, BitmapRepository.getScreenshot())
            assertSame(replacementManager, service.copyTextManager)
            assertSame(replacementPreview, ReflectionHelpers.getField<ActivationCapturePreview>(service, "heldPreview"))
            assertTrue(OverlayNavigation.captureOpen)
        } finally {
            replacementManager.release(); serviceController.destroy()
            oldBitmap.recycle(); replacementBitmap.recycle()
        }
    }
}
