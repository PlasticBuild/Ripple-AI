package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class CaptureImageGeometryTest {
    @Test fun landscapeSnapshotIsCenteredWithoutStretchingOnPortraitScreen() {
        val fit = CaptureImageGeometry(1600, 900, 400f, 800f)
        assertEquals(.25f, fit.scale, .0001f)
        assertEquals(0f, fit.left, .0001f); assertEquals(287.5f, fit.top, .0001f)
        assertEquals(450, fit.imageY(400f)); assertEquals(800, fit.imageX(200f))
        assertEquals(0, fit.imageY(0f)); assertEquals(900, fit.imageY(800f))
    }
    @Test fun portraitSnapshotOnLandscapeScreenKeepsOcrAndCropCoordinatesAligned() {
        val fit = CaptureImageGeometry(400, 800, 1200f, 600f)
        assertEquals(450f, fit.left, .0001f); assertEquals(0f, fit.top, .0001f)
        for (point in listOf(0, 40, 200, 400)) assertEquals(point, fit.imageX(fit.viewX(point)))
        for (point in listOf(0, 80, 400, 800)) assertEquals(point, fit.imageY(fit.viewY(point)))
        assertEquals(0, fit.imageX(0f)); assertEquals(400, fit.imageX(1200f))
    }
    @Test fun sameAspectCaptureRetainsItsOriginalCoordinateMapping() {
        val fit = CaptureImageGeometry(1080, 2400, 540f, 1200f)
        assertEquals(0f, fit.left, 0f); assertEquals(0f, fit.top, 0f)
        assertEquals(216, fit.imageX(108f)); assertEquals(960, fit.imageY(480f))
    }
}
