package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.MutableState
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.ui.components.TextNode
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
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/** Real processor/manager/Activity paths, with injected provider answers; no OCR/JNI or HTTP. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ScreenChatFreshPrivacyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
    private val other = Bitmap.createBitmap(9, 9, Bitmap.Config.ARGB_8888)
    private val processors = mutableListOf<ScreenProcessing>()
    private val managers = mutableListOf<CopyTextOverlayManager>()
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
    @Before fun setup() {
        BitmapRepository.clear()
        CaptureWorkLifecycle.resetForTest()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        ProcessingSettings.setTranslationPreferred(app, ProcessingMode.ONLINE)
        ProcessingSettings.setCopyEnabled(app, true)
        ProcessingSettings.setTranslationEnabled(app, true)
        OnlineMediaSettings.setAskEveryTime(app, false)
        LumoBackgroundSettings.setEnabled(app, true)
        LumoBackgroundSettings.setMode(app, LumoBackgroundMode.EXPLAIN_SCREEN)
        LumoBackgroundSettings.setProvider(app, ChatProvider.LUMO.key)
        BitmapRepository.setScreenshot(image, app)
        BitmapRepository.setGhost(image, true)
    }
    @After fun cleanup() {
        managers.forEach(CopyTextOverlayManager::release)
        processors.forEach(ScreenProcessing::close)
        BitmapRepository.clear(); CaptureWorkLifecycle.resetForTest()
        image.recycle(); other.recycle(); idle()
    }
    private fun assertDormant(manager: CopyTextOverlayManager) {
        assertEquals(ProcessingMode.LOCAL, manager.processing.state.value.preferred)
        assertFalse(ReflectionHelpers.getField<Boolean>(manager.processing, "started"))
        assertNull(ReflectionHelpers.getField<Any?>(manager.processing, "onlineJob"))
        assertNull(ReflectionHelpers.getField<Any?>(manager.processing, "warmJob"))
        val scan = ReflectionHelpers.getField<Any>(manager, "recognition")
        assertNull(ReflectionHelpers.getField<Any?>(scan, "pending"))
    }

    @Test fun ghostToNormalFreshCallbackAndSameBitmapReloadNeverStartTheOldCaptureProcessor() {
        // The controller supplies a real attached Activity context without
        // onCreate's capture/Compose launch, microphone, window or OCR work.
        val activity = Robolectric.buildActivity(OverlayActivity::class.java).get()
        ReflectionHelpers.setField(activity, "ownsCapture", true)
        ReflectionHelpers.setField(activity, "ownedCaptureBitmap", image)
        ReflectionHelpers.getField<MutableState<Bitmap?>>(activity, "screenshot").value = image
        val fresh = OverlayActivity::class.java.getDeclaredMethod("freshCaptureChat", Bitmap::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        assertEquals(true, fresh.invoke(activity, image, false))
        assertEquals(false, BitmapRepository.captureGhost(image))
        assertTrue(BitmapRepository.passivePreparationSuppressed(image))
        fun manager() = requireNotNull(ReflectionHelpers.getField<MutableState<CopyTextOverlayManager?>>(activity, "manager").value).also {
            if (it !in managers) managers += it
        }
        assertDormant(manager())
        repeat(2) {
            OverlayActivity::class.java.getDeclaredMethod("changeCaptureGhost", java.lang.Boolean.TYPE)
                .apply { isAccessible = true }.invoke(activity, true)
            assertDormant(manager())
            OverlayActivity::class.java.getDeclaredMethod("changeCaptureGhost", java.lang.Boolean.TYPE)
                .apply { isAccessible = true }.invoke(activity, false)
            manager().prepareText(); manager().processing.refreshNetwork(true); idle()
            assertDormant(manager())
        }
        // Re-adopting the same bitmap and reloading the Activity must not reset
        // permission to the saved online defaults.
        BitmapRepository.setScreenshot(image, app)
        OverlayActivity::class.java.getDeclaredMethod("loadCapture", Intent::class.java)
            .apply { isAccessible = true }.invoke(activity, Intent())
        assertDormant(manager())
        val pause = CopyTextOverlayManager::class.java.getDeclaredMethod("pauseWork").apply { isAccessible = true }
        val resume = CopyTextOverlayManager::class.java.getDeclaredMethod("resumeWork").apply { isAccessible = true }
        pause.invoke(manager()); resume.invoke(manager()); manager().processing.refreshNetwork(true); idle()
        assertDormant(manager())
        assertFalse(fresh.invoke(activity, other, false) as Boolean)
        assertTrue(BitmapRepository.passivePreparationSuppressed(image))
    }

    @Test fun savedOnlineDefaultsAndDifferentBackgroundProviderStayDormantAfterPrivateFreshChat() {
        assertTrue(BitmapRepository.suppressPassivePreparation(image))
        BitmapRepository.setGhost(image, false)
        var reads = 0; var uploads = 0; var localAi = 0; var warmups = 0; var background = 0
        val nodes = listOf(TextNode("synthetic", "Private old capture", Rect(0, 0, 6, 6), emptyList()))
        val processor = ScreenProcessing(app, image, local = { reads++; nodes }, internetReady = { true },
            request = { input, _, source, target -> uploads++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) },
            warm = { _, _ -> warmups++ },
            localAiRequest = { input, _, source, target -> localAi++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) },
            allowOnline = true, allowPassivePreparation = false).also(processors::add)
        processor.start(); processor.activateFeature(true); processor.refreshNetwork(true); idle()
        processor.activateFeature(false); processor.pause(); processor.resume(); processor.hostResumed(); processor.retry(); idle()
        // Preferences/network refreshes are not an explicit provider choice.
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        ProcessingSettings.setTranslationPreferred(app, ProcessingMode.ONLINE)
        processor.languages("auto", "de"); processor.refreshNetwork(true); idle()
        assertEquals(ProcessingMode.LOCAL, processor.state.value.preferred)
        assertEquals(0, reads); assertEquals(0, uploads); assertEquals(0, localAi); assertEquals(0, warmups)
        // New chat is Local AI; the enabled background engine is Lumo. The
        // actual last-call gate must protect that other engine too.
        assertEquals(ChatProvider.LUMO.key, LumoBackgroundSettings.options(app).providerId)
        val skipped = CaptureGhostPolicy.preparePassively(false, image) { background++; "Would prepare Lumo" }
        assertNull(skipped); assertEquals(0, background)
        assertEquals(false, BitmapRepository.captureGhost(image))
    }

    @Test fun explicitProviderChoiceRemainsAvailableWithoutRestoringPassiveWarmup() {
        BitmapRepository.suppressPassivePreparation(image)
        BitmapRepository.setGhost(image, false)
        val nodes = listOf(TextNode("synthetic", "User explicitly chose this text tool", Rect(0, 0, 6, 6), emptyList()))
        var uploads = 0; var warmed = 0
        val processor = ScreenProcessing(app, image, local = { nodes }, internetReady = { true },
            request = { input, _, source, target -> uploads++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) },
            warm = { _, _ -> warmed++ }, allowOnline = true, allowPassivePreparation = false).also(processors::add)
        processor.start(); processor.activateFeature(false); idle()
        assertEquals(0, uploads)
        processor.selectForFeature(ProcessingMode.ONLINE, false); idle()
        assertEquals(1, uploads); assertEquals(0, warmed)
        assertTrue(processor.state.value.copyAssisted)
    }

    @Test fun pendingTranslateTapIsIgnoredIfTheScreenLocksBeforeDispatch() {
        val lock=shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        val manager=CopyTextOverlayManager(app,image,localOnly=true,passivePreparation=false).also(managers::add)
        lock.setIsDeviceLocked(true)
        try {
            assertFalse(manager.startProcessingForExplicitTool(image))
            assertDormant(manager)
        } finally { lock.setIsDeviceLocked(false) }
        assertTrue(manager.startProcessingForExplicitTool(image))
    }

    @Test fun directTranslateWithoutOpeningCopyGetsTheExactEnabledLocalChooserWithoutPassiveWork() {
        BitmapRepository.suppressPassivePreparation(image)
        BitmapRepository.setGhost(image, false)
        val manager = CopyTextOverlayManager(app, image, localOnly = false, passivePreparation = false).also(managers::add)
        manager.prepareText(); idle(); assertDormant(manager)
        assertNull(ScreenProcessing.current())
        assertFalse(manager.startProcessingForExplicitTool(other))
        assertTrue(manager.startProcessingForExplicitTool(image))
        assertSame(manager.processing, ScreenProcessing.current())
        assertEquals(ProcessingMode.LOCAL, manager.processing.state.value.preferred)
        val session = ScreenTranslator.Session(app, image, Runnable {})
        try {
            assertSame(manager.processing, session.processing)
            assertTrue(session.modeButton.isEnabled)
            assertEquals(ProcessingMode.LOCAL, session.processing.state.value.preferred)
            assertTrue(ReflectionHelpers.getField<Boolean>(manager.processing, "started"))
            assertNull(ReflectionHelpers.getField<Any?>(manager.processing, "onlineJob"))
            assertNull(ReflectionHelpers.getField<Any?>(manager.processing, "warmJob"))
            val recognition = ReflectionHelpers.getField<Any>(manager, "recognition")
            assertNull(ReflectionHelpers.getField<Any?>(recognition, "pending"))
        } finally { session.close() }
        manager.release()
        assertFalse(manager.startProcessingForExplicitTool(image))
        assertNull(ScreenProcessing.current())
    }

    @Test fun onlyAGenuinelyNewBitmapOrClearRestoresPassivePreparation() {
        assertTrue(BitmapRepository.suppressPassivePreparation(image))
        BitmapRepository.setScreenshot(image, app)
        assertFalse(CaptureGhostPolicy.permitsPassivePreparation(false, image))
        BitmapRepository.setScreenshot(other, app)
        assertFalse(BitmapRepository.passivePreparationSuppressed(other))
        var preparations = 0
        assertEquals("Fresh capture", CaptureGhostPolicy.preparePassively(false, other) { preparations++; "Fresh capture" })
        assertEquals(1, preparations)
        assertNull(CaptureGhostPolicy.preparePassively(false, image) { preparations++; "Stale old capture" })
        assertEquals(1, preparations)
        assertFalse(BitmapRepository.suppressPassivePreparation(image))
        BitmapRepository.suppressPassivePreparation(other); BitmapRepository.clear()
        BitmapRepository.setScreenshot(other, app)
        assertFalse(BitmapRepository.passivePreparationSuppressed(other))
    }
}
