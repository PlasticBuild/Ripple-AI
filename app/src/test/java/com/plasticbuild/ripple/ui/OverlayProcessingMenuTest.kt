package com.plasticbuild.ripple.ui

import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test

class OverlayProcessingMenuTest {
    @Test fun portraitKeepsMenuUnderItsTopRightAnchor() {
        val safe = overlayMenuBounds(IntSize(400, 900), OverlayMenuInsets(0, 24, 0, 24), 8)
        val point = overlayMenuPosition(IntRect(336, 40, 384, 88), safe, IntSize(260, 400), LayoutDirection.Ltr, 8)
        assertEquals(IntOffset(124, 96), point)
    }

    @Test fun shortLandscapePaneFitsBetweenCutoutAndNavigationInsets() {
        val safe = overlayMenuBounds(IntSize(700, 260), OverlayMenuInsets(38, 24, 0, 24), 8)
        val pane = IntSize(260, safe.height)
        val point = overlayMenuPosition(IntRect(636, 40, 684, 88), safe, pane, LayoutDirection.Ltr, 8)
        assertEquals(IntOffset(424, 32), point)
        assertEquals(228, point.y + pane.height)
        assertTrue(point.x >= safe.left)
    }

    @Test fun narrowSplitWindowConstrainsWidthInsteadOfExtendingOffScreen() {
        val safe = overlayMenuBounds(IntSize(220, 500), OverlayMenuInsets(14, 0, 18, 0), 8)
        val point = overlayMenuPosition(IntRect(160, 16, 208, 64), safe, IntSize(safe.width, 300), LayoutDirection.Ltr, 8)
        assertEquals(172, safe.width)
        assertEquals(safe.left, point.x)
        assertEquals(194, point.x + safe.width)
    }

    @Test fun rightToLeftAnchorsAtTheControlsLeftEdge() {
        val safe = overlayMenuBounds(IntSize(400, 900), OverlayMenuInsets(0, 0, 0, 0), 8)
        val point = overlayMenuPosition(IntRect(16, 40, 64, 88), safe, IntSize(260, 400), LayoutDirection.Rtl, 8)
        assertEquals(IntOffset(16, 96), point)
    }

    @Test fun foldOrResizeRecalculatesAvailableHeightAndClampsPosition() {
        val insets = OverlayMenuInsets(0, 24, 0, 32)
        val unfolded = overlayMenuBounds(IntSize(960, 720), insets, 8)
        val rotated = overlayMenuBounds(IntSize(720, 340), insets, 8)
        assertTrue(rotated.height < unfolded.height)
        val point = overlayMenuPosition(IntRect(656, 40, 704, 88), rotated, IntSize(260, rotated.height), LayoutDirection.Ltr, 8)
        assertEquals(rotated.top, point.y)
        assertEquals(300, point.y + rotated.height)
    }

    @Test fun transientTinyWindowAndOversizedInsetsNeverProduceNegativeConstraints() {
        val safe = overlayMenuBounds(IntSize.Zero, OverlayMenuInsets(100, 100, 100, 100), 8)
        assertEquals(IntRect(0, 0, 1, 1), safe)
        assertEquals(IntOffset.Zero, overlayMenuPosition(IntRect(30, 30, 78, 78), safe, IntSize(1, 1), LayoutDirection.Ltr, 8))
    }
}
