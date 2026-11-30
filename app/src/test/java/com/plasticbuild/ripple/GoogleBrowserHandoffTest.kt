package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class GoogleBrowserHandoffTest {
    @Test fun browserReimportsOriginalCropInsteadOfWebViewSession(){
        val original="https://lens.google.com/uploadbyurl?url=https%3A%2F%2Flegacy-photo.invalid%2Fselected.jpg&cs=1"
        assertEquals(original,GoogleBrowserHandoff.portableUrl(original,"https://www.google.com/search?udm=50&vsrid=webview-session"))
        val classic="https://www.google.com/searchbyimage?image_url=https%3A%2F%2Flegacy-photo.invalid%2Fselected.jpg"
        assertEquals(classic,GoogleBrowserHandoff.portableUrl(classic,"https://www.google.com/search?vsrid=webview-session"))
        val modern="https://lens.google.com/v3/upload?url=https%3A%2F%2Flegacy-photo.invalid%2Fselected.jpg"
        assertEquals(modern,GoogleBrowserHandoff.portableUrl(modern,"https://www.google.com/search?vsrid=webview-session"))
    }
    @Test fun textVerificationAndExternalPagesKeepTheirCurrentUrl(){
        val image="https://lens.google.com/uploadbyurl?url=https%3A%2F%2Flegacy-photo.invalid%2Fselected.jpg"
        for(url in listOf("https://www.google.com/sorry/index","https://accounts.google.com/","https://www.google.com/preferences","https://example.org/article"))assertEquals(url,GoogleBrowserHandoff.portableUrl(image,url))
        val text="https://www.google.com/search?udm=2&q=cat"
        assertEquals(text,GoogleBrowserHandoff.portableUrl("https://www.google.com/search?q=cat",text))
    }
    @Test fun categoryIntentsAndGoogleWrappersStayGoogleNavigations(){
        val category="https://www.google.com/search?udm=48&vsrid=original-crop"
        val wrapped="https://www.google.com/url?q="+android.net.Uri.encode(category)
        assertEquals(category,SearchLinkRouting.browserDestination(wrapped))
        assertFalse(SearchLinkRouting.opensResult("Google",SearchLinkRouting.browserDestination(wrapped)))
        val intent="intent://www.google.com/search?udm=48&vsrid=original-crop#Intent;scheme=https;package=com.google.android.googlequicksearchbox;end"
        assertEquals(category,SearchLinkRouting.browserDestination(intent))
        assertFalse(SearchLinkRouting.opensResult("Google",SearchLinkRouting.browserDestination(intent)))
        for(url in listOf(category,"https://www.google.com/search?udm=26&vsrid=crop","https://lens.google.com/v3/results"))
            assertEquals(SearchLinkRouting.Action.EMBED,SearchLinkRouting.action("Google",url,true,true,false,false,"GET"))
    }
    @Test fun externalIntentFallbackUsesOnlyItsHttpUrl(){
        val target="https://example.org/article?q=a%20b#photo"
        val intent="intent://ignored#Intent;scheme=custom;package=untrusted.app;S.browser_fallback_url="+android.net.Uri.encode(target)+";end"
        assertEquals(target,SearchLinkRouting.browserDestination(intent))
        val unsafe="intent://ignored#Intent;scheme=custom;S.browser_fallback_url=javascript%3Aalert(1);end"
        assertEquals(unsafe,SearchLinkRouting.browserDestination(unsafe))
    }
}
