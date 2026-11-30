package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OverlayRulesLiveSizeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("overlay_prefs",0)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun editorUsesLiveResolutionForCurrentPanelEvenBeforeAccessibilityObservesResolutionChange() {
        val live = ActivationDisplays.currentMetrics(app)
        val current = OverlayRules.active(live)
        for (id in listOf(current,current xor 1)) {
            val key = "fold_seen_${OverlayRules.IDS[id]}"
            prefs.edit().putInt("${key}_width",900).putInt("${key}_height",1600).commit()
        }
        val before = prefs.all.toMap()
        assertArrayEquals(intArrayOf(live.widthPixels,live.heightPixels),OverlayRules.targetSize(app,0,0))
        assertArrayEquals(intArrayOf(live.widthPixels,live.heightPixels),OverlayRules.targetSize(app,current/2+1,current%2+1))
        assertArrayEquals(intArrayOf(live.heightPixels,live.widthPixels),OverlayRules.targetSize(app,current/2+1,(current xor 1)%2+1))
        assertEquals(before,prefs.all)
    }

    @Test fun foldedAwayPanelStillUsesItsOwnLastObservedDimensions() {
        val current = OverlayRules.active(ActivationDisplays.currentMetrics(app))
        val other = current xor 2
        val key = "fold_seen_${OverlayRules.IDS[other]}"
        prefs.edit().putInt("${key}_width",1768).putInt("${key}_height",2208).commit()
        assertArrayEquals(intArrayOf(1768,2208),OverlayRules.targetSize(app,other/2+1,other%2+1))
        assertArrayEquals(intArrayOf(2208,1768),OverlayRules.targetSize(app,other/2+1,(other xor 1)%2+1))
    }
}
