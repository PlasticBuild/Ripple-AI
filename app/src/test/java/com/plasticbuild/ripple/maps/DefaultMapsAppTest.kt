package com.plasticbuild.ripple.maps

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class DefaultMapsAppTest {
    private val context = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("geo:48.8584,2.2945?q=48.8584,2.2945(Place)")
    @Test fun noPreferenceUsesChooserWithExactPlace() {
        DefaultMapsApp.select(context, "")
        val request = DefaultMapsApp.openIntent(context, uri)
        assertEquals(Intent.ACTION_CHOOSER, request.action)
        @Suppress("DEPRECATION") val target = request.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(uri, target.data); assertNull(target.`package`)
    }
    @Test fun savedInstalledChoiceBypassesChooserAndSurvivesReread() {
        val request = Intent(Intent.ACTION_VIEW, uri).setPackage("test.maps")
        shadowOf(context.packageManager).addResolveInfoForIntent(request, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName="test.maps"; name="test.maps.Main"; enabled=true; exported=true
                applicationInfo=ApplicationInfo().apply { packageName="test.maps"; enabled=true } }
        })
        DefaultMapsApp.select(context, "test.maps")
        assertEquals("test.maps", DefaultMapsApp.selected(context))
        val opened = DefaultMapsApp.openIntent(context, uri)
        assertEquals(Intent.ACTION_VIEW, opened.action); assertEquals("test.maps", opened.`package`); assertEquals(uri, opened.data)
    }
    @Test fun removedExplicitChoiceCannotRedirectToAnotherHandler() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val place = MapPlace(48.8584, 2.2945, "Place")
        val fallback = Intent(Intent.ACTION_VIEW, place.geoUri())
        shadowOf(activity.packageManager).addResolveInfoForIntent(fallback, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName="fallback.maps"; name="fallback.maps.Main"; enabled=true; exported=true
                applicationInfo=ApplicationInfo().apply { packageName="fallback.maps"; enabled=true }
            }
        })
        DefaultMapsApp.select(activity, "previous.maps")
        assertEquals("fallback.maps", MapsBridge.resolve(activity, place, false).targetPackage)
        assertThrows(android.content.ActivityNotFoundException::class.java) {
            MapsBridge.resolve(activity, place, false, "removed.maps")
        }
        assertEquals("previous.maps", DefaultMapsApp.selected(activity))
    }

    @Test fun removedChoiceFallsBackWithoutChangingStoredPreference() {
        DefaultMapsApp.select(context, "removed.maps")
        assertEquals(Intent.ACTION_CHOOSER, DefaultMapsApp.openIntent(context, uri).action)
        assertEquals("removed.maps", DefaultMapsApp.selected(context))
        DefaultMapsApp.select(context, "")
    }
}
