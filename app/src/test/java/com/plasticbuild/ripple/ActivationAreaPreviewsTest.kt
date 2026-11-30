package com.plasticbuild.ripple

import android.graphics.Color
import android.graphics.Insets
import android.view.View
import android.view.WindowManager
import com.plasticbuild.ripple.data.OverlaySegment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ActivationAreaPreviewsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private class Windows {
        val attached = linkedMapOf<View, WindowManager.LayoutParams>()
        val manager = Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) { proxy, method, args ->
            when (method.name) {
                "addView", "updateViewLayout" -> {
                    val view = args!![0] as View
                    val params = args[1] as WindowManager.LayoutParams
                    view.layoutParams = params
                    attached[view] = params
                    null
                }
                "removeView", "removeViewImmediate" -> { attached.remove(args!![0]); null }
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Recording activation preview windows"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as WindowManager
    }
    private fun geometry(width: Int = 1080, height: Int = 2400) = WindowManager.LayoutParams().apply {
        this.width=384; this.height=180; x=348; y=2220
        ActivationDisplays.fit(this,1080,2400,width,height)
    }

    @Test fun effectivePreviewMatchesLiveTargetForBothNavigationPoliciesWithoutChangingSavedSegment() {
        val windows = Windows()
        val previews = ActivationAreaPreviews()
        val preferencesBefore = app.getSharedPreferences("overlay_prefs", 0).all.toMap()
        previews.begin(app, windows.manager)
        for ((width, height) in listOf(1080 to 2400, 1440 to 3120, 2160 to 1800, 1800 to 2160)) {
            for (coverNavigation in listOf(false, true)) {
                val saved = OverlaySegment(width = 384, height = 180, xOffset = 348, yOffset = 2220,
                    ruleReferenceWidth = 1080, ruleReferenceHeight = 2400,
                    coverNavigationButtons = coverNavigation)
                val savedBefore = saved.copy(gestures = saved.gestures.toMutableMap(),
                    gestureData = saved.gestureData.toMutableMap())
                val projected = ActivationGeometry.project(saved, width, height, 3f)
                val touch = WindowManager.LayoutParams().apply {
                    this.width = projected.width; this.height = projected.height
                    x = projected.xOffset; y = projected.yOffset
                    ActivationDisplays.fit(this, width, height, width, height)
                }
                ActivationNavigationInsets.avoidButtons(touch, width, height, Insets.of(0, 0, 0, 144),
                    saved.coverNavigationButtons)
                val touchFlags = touch.flags
                previews.show(0, touch, Color.BLUE, true)
                val visual = windows.attached.values.single()
                assertEquals(listOf(touch.x, touch.y, touch.width, touch.height),
                    listOf(visual.x, visual.y, visual.width, visual.height))
                assertEquals(if (coverNavigation) height else height - 144, visual.y + visual.height)
                assertEquals(projected.width, visual.width)
                assertEquals(projected.height, visual.height)
                assertEquals(savedBefore, saved)
                assertEquals(touchFlags, touch.flags)
                assertTrue(visual.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                assertTrue(visual.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
                assertEquals(0, visual.fitInsetsTypes)
                assertEquals("Ripple activation area preview 1", visual.title)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                    windows.attached.keys.single().importantForAccessibility)
            }
        }
        assertEquals(preferencesBefore, app.getSharedPreferences("overlay_prefs", 0).all)
        previews.close()
        assertTrue(windows.attached.isEmpty())
    }

    @Test fun previewGeometryChangesReuseWindowAndNeverPersistOrRewriteConfiguredCoordinates() {
        val before = app.getSharedPreferences("overlay_prefs",0).all.toMap()
        val windows = Windows()
        val previews = ActivationAreaPreviews()
        previews.begin(app,windows.manager)
        val saved = geometry()
        previews.show(0,saved,Color.BLUE,true)
        val first = windows.attached.keys.single()
        saved.x=17; saved.y=25
        previews.show(0,saved,Color.RED,false)
        assertSame(first,windows.attached.keys.single())
        assertEquals(17,windows.attached.values.single().x)
        assertEquals(25,windows.attached.values.single().y)
        assertEquals(before,app.getSharedPreferences("overlay_prefs",0).all)
        previews.close()
    }

    @Test fun rebindTrimAndCloseRemoveAllPreviewWindowsFromTheirOwningDisplay() {
        val first = Windows(); val next = Windows()
        val previews = ActivationAreaPreviews()
        previews.begin(app,first.manager)
        previews.show(0,geometry(),Color.BLUE,false)
        previews.show(1,geometry(),Color.BLUE,true)
        assertEquals(2,first.attached.size)
        previews.trim(1)
        assertEquals(1,first.attached.size)
        previews.begin(app,next.manager)
        assertTrue(first.attached.isEmpty())
        previews.show(0,geometry(1440,3120),Color.BLUE,true)
        assertEquals(1,next.attached.size)
        previews.close(); previews.close()
        assertTrue(first.attached.isEmpty()); assertTrue(next.attached.isEmpty())
        previews.show(0,geometry(),Color.BLUE,true)
        assertTrue(next.attached.isEmpty())
    }

    @Test fun rejectedAddAndUpdateAreReportedAndCanBeRetried() {
        val attached = linkedMapOf<View, WindowManager.LayoutParams>()
        var rejectAdd = true
        var rejectUpdate = false
        val manager = Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) { proxy, method, args ->
            when (method.name) {
                "addView" -> {
                    if (rejectAdd) throw WindowManager.BadTokenException("Synthetic guide add rejection")
                    val view = args!![0] as View
                    val params = args[1] as WindowManager.LayoutParams
                    view.layoutParams = params
                    attached[view] = params
                    null
                }
                "updateViewLayout" -> {
                    if (rejectUpdate) throw WindowManager.BadTokenException("Synthetic guide update rejection")
                    val view = args!![0] as View
                    val params = args[1] as WindowManager.LayoutParams
                    view.layoutParams = params
                    attached[view] = params
                    null
                }
                "removeView", "removeViewImmediate" -> { attached.remove(args!![0]); null }
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Failing activation preview windows"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as WindowManager
        val previews = ActivationAreaPreviews()
        previews.begin(app, manager)
        assertFalse(previews.show(0, geometry(), Color.BLUE, true))
        assertTrue(attached.isEmpty())
        rejectAdd = false
        assertTrue(previews.show(0, geometry(), Color.BLUE, true))
        assertEquals(1, attached.size)
        rejectUpdate = true
        assertFalse(previews.show(0, geometry(), Color.RED, false))
        assertTrue(attached.isEmpty())
        rejectUpdate = false
        assertTrue(previews.show(0, geometry(), Color.RED, false))
        assertEquals(1, attached.size)
        previews.close()
        assertTrue(attached.isEmpty())
    }
}
