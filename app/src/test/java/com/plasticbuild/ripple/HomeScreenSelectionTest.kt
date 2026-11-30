package com.plasticbuild.ripple

import android.content.Intent
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HomeScreenSelectionTest {
    private fun intent(ticket: ScreenSelectionTicket) = Intent()
        .putExtra(HomeScreenSelection.EXTRA_HOME_LUMO, ticket.target)
        .putExtra(HomeScreenSelection.EXTRA_REQUEST, ticket.id)

    @Test fun selectionRequiresTheExplicitCaptureAndItsCompletedScreenshot() {
        val ticket = ScreenSelectionTicket("chat-a", "local")
        assertFalse(ticket.accepts(intent(ticket)))
        assertFalse(ticket.captured())
        assertTrue(ticket.beginCapture())
        assertFalse(ticket.beginCapture())
        assertFalse(ticket.accepts(intent(ticket)))
        assertTrue(ticket.captured())
        assertTrue(ticket.accepts(intent(ticket)))
        assertFalse(ticket.captured())
    }

    @Test fun cancellationAtAnyStageCannotBeRevivedByALateScreenshot() {
        repeat(3) { stage ->
            val ticket = ScreenSelectionTicket("chat-a", "local")
            if (stage > 0) ticket.beginCapture()
            if (stage > 1) ticket.captured()
            ticket.cancel()
            assertFalse(ticket.active)
            assertFalse(ticket.beginCapture())
            assertFalse(ticket.captured())
            assertFalse(ticket.accepts(intent(ticket)))
        }
    }

    @Test fun aReplacementForTheSameChatCannotAcceptAnOldCapture() {
        val old = ScreenSelectionTicket("chat-a", "local")
        val current = ScreenSelectionTicket("chat-a", "local")
        current.beginCapture(); current.captured()
        assertNotEquals(old.id, current.id)
        assertFalse(current.accepts(intent(old)))
        assertTrue(current.accepts(intent(current)))
    }

    @Test fun urlOnlyOrWrongChatCannotAcceptACaptureTicket() {
        val ticket = ScreenSelectionTicket("chat-a", "local")
        ticket.beginCapture(); ticket.captured()
        assertFalse(ticket.accepts(Intent().putExtra(HomeScreenSelection.EXTRA_HOME_LUMO, ticket.target)))
        assertFalse(ticket.accepts(intent(ticket).putExtra(HomeScreenSelection.EXTRA_HOME_LUMO, "chat-b")))
        assertFalse(ticket.accepts(Intent()))
    }

    @Test fun anIntentCannotRestoreAProcessDeadSelection() {
        val ticket = ScreenSelectionTicket("chat-a", "local")
        ticket.beginCapture(); ticket.captured()
        assertNull(HomeScreenSelection.target(intent(ticket)))
    }

    @Test fun dragIsClampedInsideTheActualSystemBarAndCutoutInsets() {
        val area = Rect(24, 82, 1056, 2280)
        assertEquals(24 to 82, HomeCapturePosition.clamp(-900, -50, 552, 168, area))
        assertEquals(504 to 2112, HomeCapturePosition.clamp(1800, 3000, 552, 168, area))
        assertEquals(200 to 1200, HomeCapturePosition.clamp(200, 1200, 552, 168, area))
    }

    @Test fun rotationPreservesTheRelativeDragPositionAndKeepsCancelOnScreen() {
        val portrait = Rect(0, 80, 1080, 2300)
        val landscape = Rect(80, 0, 2300, 1000)
        val next = HomeCapturePosition.reposition(528, 80, 552, 168, portrait, 552, 168, landscape)
        assertEquals(1748 to 0, next)
        assertTrue(next.first + 552 <= landscape.right)
        assertTrue(next.second + 168 <= landscape.bottom)
    }

    @Test fun unfoldingMovesTheBubbleRelativeToTheNewDisplayWithoutChangingItsDpSize() {
        val outer = Rect(0, 60, 1080, 2340)
        val inner = Rect(40, 60, 2120, 2140)
        val next = HomeCapturePosition.reposition(264, 1116, 552, 168, outer, 552, 168, inner)
        assertEquals(804 to 1016, next)
    }

    @Test fun shrinkingToAnExtremelySmallWindowNeverUsesNegativeDragRanges() {
        val old = Rect(0, 0, 1080, 2400)
        val small = Rect(10, 20, 210, 120)
        assertEquals(10 to 20, HomeCapturePosition.reposition(500, 2000, 552, 168, old, 200, 100, small))
        assertEquals(10 to 20, HomeCapturePosition.clamp(999, 999, 200, 100, small))
    }

    @Test @Config(sdk = [29]) @Suppress("DEPRECATION")
    fun android10UsesAvailableDisplayApiAndKeepsTheBubbleInRealCoordinates() {
        assertEquals(29, Build.VERSION.SDK_INT)
        val wm = RuntimeEnvironment.getApplication().getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val actualDisplay = DisplayMetrics().also(wm.defaultDisplay::getRealMetrics)
        val area = HomeCaptureArea.usable(wm) // WindowMetrics is unavailable on this SDK.
        assertTrue(area.width() > 0 && area.height() > 0)
        assertTrue(area.left >= 0 && area.top >= 0)
        assertTrue(area.right <= actualDisplay.widthPixels && area.bottom <= actualDisplay.heightPixels)
        val point = HomeCapturePosition.clamp(Int.MAX_VALUE, Int.MAX_VALUE, 100, 50, area)
        assertTrue(point.first + 100 <= area.right && point.second + 50 <= area.bottom)
    }
}
