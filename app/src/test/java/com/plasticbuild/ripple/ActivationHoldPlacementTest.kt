package com.plasticbuild.ripple

import android.view.WindowInsets
import android.view.WindowManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ActivationHoldPlacementTest {
    @Test fun savedBottomPositionReachesEveryDisplayEdgeWithoutNavigationShift() {
        for ((width, height) in listOf(1080 to 2400, 2400 to 1080, 2160 to 1800, 1800 to 2160)) {
            val params = WindowManager.LayoutParams().apply {
                this.width = 384; this.height = 120; x = 348; y = 2280
            }
            ActivationDisplays.fit(params, 1080, 2400, width, height)
            assertEquals(height, params.y + params.height)
            assertEquals(width / 2f, params.x + params.width / 2f, 1f)
            assertEquals(0, params.fitInsetsTypes)
            assertEquals(WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, params.layoutInDisplayCutoutMode)
        }
    }

    @Test fun customPlacementAndDimensionsRemainExactOnTheSameDisplay() {
        val params = WindowManager.LayoutParams().apply { width = 300; height = 100; x = 17; y = 2100 }
        params.setFitInsetsTypes(WindowInsets.Type.systemBars())
        ActivationDisplays.fit(params, 1080, 2400, 1080, 2400)
        assertEquals(17, params.x); assertEquals(2100, params.y)
        assertEquals(300, params.width); assertEquals(100, params.height)
        assertEquals(0, params.fitInsetsTypes)
    }

    @Test fun maximumEditorPositionClampsOnlyToPhysicalDisplayBounds() {
        val params = WindowManager.LayoutParams().apply { width = 300; height = 100; x = 1080; y = 2400 }
        ActivationDisplays.fit(params, 1080, 2400, 1080, 2400)
        assertEquals(780, params.x); assertEquals(2300, params.y)
        assertEquals(2400, params.y + params.height)
    }

    @Test @Config(sdk = [29]) fun androidTenStillFitsToThePhysicalBottom() {
        val params = WindowManager.LayoutParams().apply { width = 300; height = 100; x = 17; y = 2400 }
        ActivationDisplays.fit(params, 1080, 2400, 1080, 2400)
        assertEquals(2300, params.y)
        assertEquals(2400, params.y + params.height)
    }
}
