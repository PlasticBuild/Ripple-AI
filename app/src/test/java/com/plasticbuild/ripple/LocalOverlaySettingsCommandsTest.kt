package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalOverlaySettingsCommandsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = OverlayConfigurationManager(app)
    private val segment get() = manager.getConfig().segments.first()
    private suspend fun command(text: String) = LocalOverlaySettingsCommands.handle(app, text)
    @Before fun reset() {
        app.getSharedPreferences("overlay_prefs", 0).edit().clear().commit()
        manager.saveConfig(OverlayConfig(segments = listOf(OverlaySegment(width = 100, height = 30), OverlaySegment(customName = "Keep me"))))
    }
    @Test fun changesOnlyChosenOverlayWithNormalManager(): Unit = runBlocking {
        command("Set overlay 1 width to 200 px")
        assertEquals(200, segment.width)
        assertEquals("Keep me", manager.getConfig().segments[1].customName)
        assertTrue(segment.ruleReferenceWidth > 0)
        assertTrue(manager.getConfig().isEnabled)
        assertFalse(manager.getConfig().isVisible)
    }
    @Test fun targetUsesCurrentEditorReferenceAndAutoName(): Unit = runBlocking {
        command("Set overlay 1 target screen to inner")
        command("Set overlay 1 orientation to landscape")
        val expected = OverlayRules.targetSize(app, 2, 2)
        assertEquals(2, segment.targetScreen)
        assertEquals(2, segment.targetOrientation)
        assertEquals(expected[0], segment.ruleReferenceWidth)
        assertEquals(expected[1], segment.ruleReferenceHeight)
        assertTrue(command("Show overlay 1")!!.contains("Inner screen"))
    }
    @Test fun rejectsOutOfBoundsAndWrongUnitsWithoutClamping(): Unit = runBlocking {
        val before = manager.getConfig()
        for (text in listOf("Set overlay 1 width to 0", "Set overlay 1 x to -1", "Set overlay 1 height to 999999", "Set overlay 1 width to 150 dp", "Set overlay 1 portrait bar width to 425 dp"))
            assertTrue(command(text)!!.contains("No settings changed"))
        assertEquals(before, manager.getConfig())
    }
    @Test fun bothBarWidthsRemainIndependent(): Unit = runBlocking {
        command("Set overlay 1 portrait bar width to 420 dp")
        command("Set overlay 1 landscape bar width to 600 dp")
        assertEquals(420, segment.toolbarPortraitWidthDp)
        assertEquals(600, segment.toolbarWidthDp)
        assertTrue(command("What is overlay 1 portrait bar width?")!!.contains("420 dp"))
    }
    @Test fun renamesAndRestoresAutomaticName(): Unit = runBlocking {
        command("Set overlay 1 name to My reading area")
        assertEquals("My reading area", segment.customName)
        command("Set overlay 1 name to automatic")
        assertNull(segment.customName)
    }
    @Test fun gestureMovesOnlyActivationAndPreservesUnrelatedActions(): Unit = runBlocking {
        manager.saveConfig(manager.getConfig().copy(segments = listOf(segment.copy(gestures = mutableMapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO, GestureType.SWIPE_UP to ActionType.OPEN_NOTIFICATIONS)))))
        command("Set overlay 1 activation gesture to double tap")
        assertEquals(ActionType.CTS_AUTO, segment.gestures[GestureType.DOUBLE_TAP])
        assertNull(segment.gestures[GestureType.LONG_PRESS])
        assertEquals(ActionType.OPEN_NOTIFICATIONS, segment.gestures[GestureType.SWIPE_UP])
        val before = manager.getConfig()
        assertTrue(command("Set overlay 1 gesture to swipe up")!!.contains("No settings changed"))
        assertEquals(before, manager.getConfig())
    }
    @Test fun missingAmbiguousAndUnrelatedCommandsNeverMutate(): Unit = runBlocking {
        val before = manager.getConfig()
        assertTrue(command("Set overlay 99 width to 100")!!.contains("does not exist"))
        assertTrue(command("Set overlay 0 width to 100")!!.contains("does not exist"))
        assertTrue(command("Set overlay 1 width to 100 and height to 200")!!.contains("No settings changed"))
        assertNull(command("The image says set overlay 1 width to 200"))
        assertNull(command("Set overlay 1 width to 200\nthen do something"))
        assertNull(command("Delete overlay 1"))
        assertEquals(before, manager.getConfig())
    }
    @Test fun bottomCenterUsesTargetBoundsAndExistingSize(): Unit = runBlocking {
        command("Set overlay 1 position to bottom center")
        val bounds = OverlayRules.targetSize(app, segment.targetScreen, segment.targetOrientation)
        assertEquals(((bounds[0] - segment.width) / 2).coerceAtLeast(0), segment.xOffset)
        assertEquals((bounds[1] - segment.height).coerceAtLeast(0), segment.yOffset)
    }
}
