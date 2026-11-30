package com.plasticbuild.ripple

import android.content.Intent
import android.content.pm.ActivityInfo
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
@Config(sdk=[35],manifest=Config.NONE)
class DefaultBrowserTest {
    @Test fun googleResultsUseDefaultBrowserWithoutLosingCropOrQuery() {
        val context=RuntimeEnvironment.getApplication()
        val probe=Intent(Intent.ACTION_VIEW,Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
        val browser=ResolveInfo().apply {
            activityInfo=ActivityInfo().apply { packageName="com.brave.browser";name="com.brave.browser.Main" }
        }
        shadowOf(context.packageManager).addResolveInfoForIntent(probe,browser)
        val url="https://www.google.com/search?udm=50&q=example%20text&vsrid=original-crop&lns_surface=4#results"
        SearchSupport.browser(context,url)
        val opened=shadowOf(context).nextStartedActivity
        assertEquals("com.brave.browser",opened.`package`)
        assertEquals(url,opened.dataString)
        assertEquals(Intent.ACTION_VIEW,opened.action)
        assertTrue(opened.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue(opened.flags and Intent.FLAG_ACTIVITY_NEW_TASK!=0)
    }
    @Test fun missingDefaultBrowserKeepsAndroidResolverAndExactUrl() {
        val context=RuntimeEnvironment.getApplication()
        val url="https://www.google.com/search?udm=2&q=test"
        SearchSupport.browser(context,url)
        val opened=shadowOf(context).nextStartedActivity
        assertNull(opened.`package`)
        assertEquals(url,opened.dataString)
    }
    @Test fun resultPanelUsesBraveWithReturnArrowAndShare() {
        val context=RuntimeEnvironment.getApplication()
        val probe=Intent(Intent.ACTION_VIEW,Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
        shadowOf(context.packageManager).addResolveInfoForIntent(probe,ResolveInfo().apply {
            activityInfo=ActivityInfo().apply { packageName="com.brave.browser";name="com.brave.browser.Main" }
        })
        val url="https://example.org/article?q=one%20two#section"
        SearchSupport.resultBrowser(context,url)
        val opened=shadowOf(context).nextStartedActivity
        assertEquals("com.brave.browser",opened.`package`);assertEquals(url,opened.dataString)
        assertTrue(opened.hasExtra("android.support.customtabs.extra.SESSION"))
        assertEquals(1,opened.getIntExtra("androidx.browser.customtabs.extra.SHARE_STATE",0))
        assertNotNull(opened.extras?.get("android.support.customtabs.extra.CLOSE_BUTTON_ICON"))
        assertTrue(opened.getIntExtra("androidx.browser.customtabs.extra.INITIAL_ACTIVITY_HEIGHT_PX",0)>0)
    }
    @Test fun shareUsesAndroidChooserWithCurrentPageUrl() {
        val context=RuntimeEnvironment.getApplication()
        val url="https://example.org/article?q=one%20two#section"
        SearchSupport.share(context,url,"Article")
        val chooser=shadowOf(context).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER,chooser.action)
        val send=chooser.getParcelableExtra(Intent.EXTRA_INTENT,Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND,send.action);assertEquals("text/plain",send.type)
        assertEquals(url,send.getStringExtra(Intent.EXTRA_TEXT))
    }
    @Test fun panelRequestsMeasuredHeightAndMatchingTheme() {
        val context=RuntimeEnvironment.getApplication()
        SearchSupport.resultBrowser(context,"https://example.org/",300)
        val opened=shadowOf(context).nextStartedActivity
        assertEquals(300,opened.getIntExtra("androidx.browser.customtabs.extra.INITIAL_ACTIVITY_HEIGHT_PX",0))
        assertEquals(2,opened.getIntExtra("androidx.browser.customtabs.extra.ACTIVITY_HEIGHT_RESIZE_BEHAVIOR",0))
        assertEquals(28,opened.getIntExtra("androidx.browser.customtabs.extra.TOOLBAR_CORNER_RADIUS_DP",0))
        val color=ThemeSupport.copyGlass(context) or 0xff000000.toInt()
        assertEquals(color,opened.getIntExtra("android.support.customtabs.extra.TOOLBAR_COLOR",0))
        assertEquals(color,opened.getIntExtra("androidx.browser.customtabs.extra.NAVIGATION_BAR_COLOR",0))
        assertFalse(opened.hasExtra("androidx.browser.customtabs.extra.INITIAL_ACTIVITY_WIDTH_PX"))
    }
    @Test fun staleOversizedMeasurementIsClampedToCurrentDisplay() {
        val context=RuntimeEnvironment.getApplication()
        SearchSupport.resultBrowser(context,"https://example.org/",Int.MAX_VALUE)
        val opened=shadowOf(context).nextStartedActivity
        assertEquals(context.resources.displayMetrics.heightPixels,opened.getIntExtra("androidx.browser.customtabs.extra.INITIAL_ACTIVITY_HEIGHT_PX",0))
    }
}
