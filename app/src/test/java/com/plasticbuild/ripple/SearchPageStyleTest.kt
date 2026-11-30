package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class SearchPageStyleTest {
    @Test fun restrictsStylingToRealProviderOrigins() {
        listOf("https://www.google.com/search?q=test", "https://lens.google.com/v3/upload?url=x", "https://www.bing.com/images/search?view=detailv2", "https://cn.bing.com/search?q=test").forEach {
            assertTrue(it, SearchPageStyle.canStyle(it))
        }
        listOf("https://tineye.com/search/abc", "https://www.tineye.com/search", "https://www.google.com.evil.test/search", "https://www.bing.com.evil.test/search", "https://yandex.com/images/search", "https://yandex.ru/search", "https://evil.test@yandex.com/images/search", "https://tineye.com@evil.test/search", "https://evil.test@tineye.com/search", "http://www.google.com/search", "https://tineye.com:8443/search", "javascript:alert(1)", "https://example.com/").forEach {
            assertFalse(it, SearchPageStyle.canStyle(it))
        }
    }
    @Test fun leavesChallengesAndAccountPagesInTheirOriginalAppearance() {
        listOf("https://www.google.com/sorry/index", "https://www.google.com/recaptcha/api2/anchor", "https://www.bing.com/challenge", "https://www.bing.com/account", "https://yandex.com/showcaptcha", "https://yandex.ru/auth", "https://tineye.com/captcha", "https://tineye.com/challenge/123", "https://tineye.com/login", "https://accounts.google.com/signin", "https://consent.google.com/m").forEach {
            assertFalse(it, SearchPageStyle.canStyle(it))
        }
    }
    @Test fun encodedChallengePathsCannotOptIntoStyling() {
        assertFalse(SearchPageStyle.canStyle("https://www.google.com/%73orry/index"))
        assertFalse(SearchPageStyle.canStyle("https://tineye.com/%63aptcha"))
    }
}
