package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import com.plasticbuild.ripple.SearchLinkRouting.Action.*

class SearchLinkRoutingTest {
    @Test fun providerToolsAndVerificationStayEmbedded() {
        listOf("Google" to "https://www.google.com/search?udm=2&q=cat",
            "Google" to "https://lens.google.com/uploadbyurl?url=https%3A%2F%2Fexample.org",
            "Google" to "https://accounts.google.com/", "Google" to "https://www.google.co.uk/sorry/",
            "Bing" to "https://www.bing.com/images/search?q=cat", "Bing" to "https://login.live.com/",
            "Yandex" to "https://yandex.com/images/search?rpt=imageview", "Yandex" to "https://yandex.ru/showcaptcha")
            .forEach{(engine,url)->assertFalse(url,SearchLinkRouting.opensResult(engine,url))}
    }
    @Test fun destinationsAndOutboundRedirectsOpenRetainedResultPanel() {
        listOf("Google" to "https://www.google.com/url?q=https%3A%2F%2Fexample.org",
            "Bing" to "https://www.bing.com/ck/a?u=encoded",
            "Google" to "https://www.google.com.evil.example/path",
            "Bing" to "https://bing.com@evil.example/path",
            "Google" to "https://store.google.com/product/phone",
            "Bing" to "https://onedrive.live.com/",
            "Google" to "https://b\u00fccher.de/article")
            .forEach{(engine,url)->assertEquals(url,OPEN_RESULT,SearchLinkRouting.action(engine,url,true,true,true,false,"GET"))}
    }
    @Test fun backgroundFramesAndScriptsNeverLaunchBrowser() {
        val url="https://example.org/article"
        assertEquals(BLOCK,SearchLinkRouting.action("Google",url,true,false,true,false,"GET"))
        assertEquals(BLOCK,SearchLinkRouting.action("Bing",url,true,true,false,false,"GET"))
        assertEquals(EMBED,SearchLinkRouting.action("Google",url,false,true,true,false,"GET"))
        assertEquals(BLOCK,SearchLinkRouting.action("Bing",url,true,true,true,false,"POST"))
        assertEquals(OPEN_RESULT,SearchLinkRouting.action("Google",url,true,true,false,true,"GET"))
        assertEquals(EMBED,SearchLinkRouting.action("TinEye",url,true,true,true,false,"GET"))
    }
    @Test fun retainedChildOwnsItsRedirectsAndForms() {
        val article="https://example.org/article?ref=google#details"
        assertEquals(OPEN_RESULT,SearchLinkRouting.action("Google",article,true,true,true,false,"GET"))
        assertEquals(EMBED,SearchLinkRouting.action("Google",article,true,true,false,false,"GET",child=true))
        assertEquals(EMBED,SearchLinkRouting.action("Google","https://example.net/login",true,true,true,false,"POST",child=true))
        assertEquals(EMBED,SearchLinkRouting.action("Linked page",article,true,true,false,false,"GET"))
    }
    @Test fun legacyTineyeIsExcludedFromGenericResultInterception() {
        assertFalse(SearchLinkRouting.opensResult("TinEye","https://tineye.com/search/abc?sort=best"))
        assertFalse(SearchLinkRouting.opensResult("TinEye","https://www.tineye.com/login"))
        assertEquals(EMBED,SearchLinkRouting.action("TinEye","https://example.org/match",true,true,true,false,"GET"))
        assertEquals(EMBED,SearchLinkRouting.action("TinEye","https://hcaptcha.com/checkcaptcha",true,true,true,false,"POST"))
        assertEquals(EMBED,SearchLinkRouting.action("Linked page","https://example.net/redirect",true,true,false,false,"GET"))
        assertEquals(EMBED,SearchLinkRouting.action("Linked page","https://example.net/form",true,true,true,false,"POST"))
        assertEquals(EMBED,SearchLinkRouting.action("Linked page","https://bücher.example/path",true,true,true,false,"GET"))
        assertEquals(EMBED,SearchLinkRouting.action("Linked page","https://user@example.net/path",true,true,true,false,"GET"))
    }
}
