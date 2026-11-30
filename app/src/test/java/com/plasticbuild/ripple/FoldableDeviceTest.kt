package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FoldableDeviceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE, false)
        app.getSharedPreferences("overlay_prefs", 0).edit().clear().commit()
    }

    @Test fun ordinaryPhoneAndTabletSizesDoNotCreateFoldCapability() {
        for ((width, height) in listOf(360 to 800, 800 to 360, 900 to 1200, 1200 to 900)) {
            val configuration = android.content.res.Configuration(app.resources.configuration).apply {
                screenWidthDp = width; screenHeightDp = height; smallestScreenWidthDp = minOf(width, height)
            }
            assertFalse(FoldableDevice.supportsDisplayTargeting(app.createConfigurationContext(configuration)))
        }
    }

    @Test fun hingeFeaturePersistsOnTheFoldedCoverAndAfterRotation() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE, true)
        for ((width, height) in listOf(320 to 840, 840 to 320, 960 to 720)) {
            val configuration = android.content.res.Configuration(app.resources.configuration).apply {
                screenWidthDp = width; screenHeightDp = height
            }
            assertTrue(FoldableDevice.supportsDisplayTargeting(app.createConfigurationContext(configuration)))
        }
    }

    @Test @Config(sdk = [31]) fun hingeSensorsRecognizeSingleAndMultipleHingesWithoutSamplingAnAngle() {
        val manager = app.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val first = ShadowSensor.newInstance(Sensor.TYPE_HINGE_ANGLE)
        val second = ShadowSensor.newInstance(Sensor.TYPE_HINGE_ANGLE)
        try {
            shadowOf(manager).addSensor(first)
            assertTrue(FoldableDevice.supportsDisplayTargeting(app))
            shadowOf(manager).addSensor(second)
            assertTrue(FoldableDevice.supportsDisplayTargeting(app))
            assertTrue("Capability checks must not listen to sensor values", shadowOf(manager).listeners.isEmpty())
        } finally { shadowOf(manager).removeSensor(first); shadowOf(manager).removeSensor(second) }
    }

    @Test @Config(sdk = [29]) fun absentCapabilitiesOnAndroidTenDoNotRequireNewFrameworkClasses() {
        assertFalse(FoldableDevice.supportsDisplayTargeting(app))
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE, true)
        assertTrue(FoldableDevice.supportsDisplayTargeting(app))
    }

    @Test fun unavailableSensorServiceDoesNotBreakOrdinaryPhoneSettings() {
        val unavailable = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.SENSOR_SERVICE) throw SecurityException("Synthetic unavailable service")
                return super.getSystemService(name)
            }
        }
        assertFalse(FoldableDevice.supportsDisplayTargeting(unavailable))
    }

    // Public interfaces with private OEM implementations verify that reflection uses
    // the public API declarations, without bundling real vendor extension code.
    interface ExtensionsApi { fun getWindowLayoutComponent(): Any? }
    interface LayoutApi { fun getSupportedWindowFeatures(): Any? }
    interface SupportedApi { fun getDisplayFoldFeatures(): Any? }
    class FoldApi
    private class Extensions(private val component: Any?) : ExtensionsApi {
        override fun getWindowLayoutComponent() = component
    }
    private class Layout(private val features: Any?) : LayoutApi {
        override fun getSupportedWindowFeatures() = features
    }
    private class Supported(private val folds: Any?) : SupportedApi {
        override fun getDisplayFoldFeatures() = folds
    }
    private fun supported(component: Any?, layoutApi: Class<*> = LayoutApi::class.java) =
        FoldableDevice.supportedFolds(Extensions(component), ExtensionsApi::class.java,
            layoutApi, SupportedApi::class.java, FoldApi::class.java)

    @Test fun stableSupportedFoldListIncludesFoldedDevicesAndTwoFoldTrifoldCapabilities() {
        assertTrue(supported(Layout(Supported(listOf(FoldApi())))))
        assertTrue(supported(Layout(Supported(listOf(FoldApi(), FoldApi())))))
        assertFalse(supported(Layout(Supported(emptyList<Any>()))))
    }

    @Test fun absentOlderOrMalformedOemExtensionsFailSafely() {
        assertFalse(supported(null))
        assertFalse(supported(Any()))
        assertFalse(supported(Layout(null)))
        assertFalse(supported(Layout(Supported("not a list"))))
        assertFalse(supported(Layout(Supported(listOf(null, "not a fold")))))
        assertFalse(supported(Layout(Supported(listOf(FoldApi()))), Any::class.java))
        assertFalse(supported(object : LayoutApi {
            override fun getSupportedWindowFeatures(): Any = throw UnsupportedOperationException("Older OEM API")
        }))
    }

    private fun TargetSettings.labels() = (0 until childCount).mapNotNull { (getChildAt(it) as? TextView)?.text?.toString() }
    @Test fun screenChoiceIsHiddenOnPhoneButOrientationWidthsAndStoredProfileArePreserved() {
        val prefs = app.getSharedPreferences("overlay_prefs", 0)
        val saved = """{"segments":[{"targetScreen":2,"targetOrientation":1,"xOffset":17,"yOffset":2030}]}"""
        prefs.edit().putString("overlay_config", saved).commit()
        val before = prefs.all.toMap()
        val view = TargetSettings(app)
        var edits = 0
        view.bind(2, 1, 1080, 2400, 600, 420) { edits++ }
        assertFalse(view.labels().contains("Screen"))
        assertFalse(view.labels().contains("Inner screen"))
        assertTrue(view.labels().contains("Orientation"))
        assertTrue(view.labels().contains("Portrait"))
        assertTrue(view.labels().contains("Portrait bar max width: 420 dp"))
        assertTrue(view.labels().contains("Landscape bar max width: 600 dp"))
        assertEquals(2, view.screen); assertEquals(1080, view.referenceWidth); assertEquals(2400, view.referenceHeight)
        assertEquals(0, edits); assertEquals(before, prefs.all)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE, true)
        view.bind(2, 1, 1080, 2400, 600, 420) { edits++ }
        assertTrue(view.labels().contains("Screen")); assertTrue(view.labels().contains("Inner screen"))
        assertEquals(0, edits); assertEquals(before, prefs.all)
    }

    @Test fun hiddenInnerProfileOrientationEditUsesPhysicalPhoneBoundsAndKeepsScreenValue() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val view = TargetSettings(activity)
        var edited: IntArray? = null
        view.bind(2, 1, 1080, 2400, 600, 420) { edited = it }
        activity.setContentView(view)
        view.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 800, 1600)
        try {
            val orientation = (0 until view.childCount).map { view.getChildAt(it) }.filterIsInstance<Button>().single { it.text == "Portrait" }
            orientation.performClick()
            val popup = shadowOf(app).latestPopupWindow
            val menu = popup.contentView as LinearLayout
            (0 until menu.childCount).map { menu.getChildAt(it) }.filterIsInstance<Button>().single { it.text == "Landscape" }.performClick()
            val bounds = OverlayRules.targetSize(activity, 0, 2)
            assertArrayEquals(intArrayOf(2, 2, bounds[0], bounds[1], 600, 420), requireNotNull(edited))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun staleDisplayRestrictionIsGeneralOnlyOnNonfoldablesAndNeverWritesPreferences() {
        val before = app.getSharedPreferences("overlay_prefs", 0).all.toMap()
        for (state in 0..3) for (screen in 1..2) {
            assertTrue(OverlayRules.matches(app, state, screen, 0))
            assertEquals(state % 2 == 0, OverlayRules.matches(app, state, screen, 1))
            assertEquals(state % 2 == 1, OverlayRules.matches(app, state, screen, 2))
        }
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE, true)
        for (state in 0..3) for (screen in 1..2) for (orientation in 0..2)
            assertEquals(OverlayRules.matches(state, screen, orientation), OverlayRules.matches(app, state, screen, orientation))
        assertEquals(before, app.getSharedPreferences("overlay_prefs", 0).all)
    }

    @Test fun toolbarWidthUsesTheSameEffectiveTargetAndCacheIncludesCapability() {
        val raw = """{"segments":[{"targetScreen":2,"targetOrientation":1,"toolbarWidthDp":720,"toolbarPortraitWidthDp":420}]}"""
        assertArrayEquals(intArrayOf(420, 480, 420, 480), OverlayBar.resolve(raw, false))
        assertArrayEquals(intArrayOf(480, 480, 420, 480), OverlayBar.resolve(raw))
        app.getSharedPreferences("overlay_prefs", 0).edit().putString("overlay_config", raw)
            .putBoolean("overlay_rules_v19", true).putBoolean("overlay_always_enabled_v26", true).commit()
        val state = OverlayRules.active(app)
        assertEquals((OverlayBar.resolve(raw, false)[state] + 24).toFloat(), OverlayBar.frameWidth(app), 0f)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE, true)
        assertEquals((OverlayBar.resolve(raw)[state] + 24).toFloat(), OverlayBar.frameWidth(app), 0f)
        assertEquals(raw, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
    }
}
