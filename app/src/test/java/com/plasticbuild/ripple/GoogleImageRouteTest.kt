package com.plasticbuild.ripple

import java.net.URLEncoder
import org.junit.Assert.*
import org.junit.Test

class GoogleImageRouteTest {
    private val image = "https://legacy-photo.invalid/test.jpg?one=a%20b&two=+value"
    private val encoded = URLEncoder.encode(image, "UTF-8")
    private val start = "https://lens.google.com/uploadbyurl?url=$encoded"
    private val v3 = "https://lens.google.com/v3/upload?url=$encoded"

    @Test fun alternatePreservesTheWholeOriginalImageWithoutASecondHostUpload() {
        assertEquals(image, GoogleImageRoute.imageUrl(start))
        assertEquals(v3, GoogleImageRoute.alternate(start))
        assertEquals(image, GoogleImageRoute.imageUrl(v3))
        assertEquals("https://www.google.com/searchbyimage?image_url=$encoded", GoogleImageRoute.alternate(v3))
    }

    @Test fun onlyOneAutomaticRecoveryRunsAcrossEndpointAndResultFailures() {
        val recovery = GoogleImageRecovery()
        assertEquals(v3, recovery.fallback(start, start, "GET", 404))
        assertNull(recovery.fallback(start, v3, "GET", 404))
        assertNull(recovery.fallback(start, "https://www.google.com/search?vsrid=expired", "GET", 410))
        recovery.reset() // Explicit Retry/new selection, not an onPageFinished callback.
        assertEquals(v3, recovery.fallback(start, "https://www.google.com/search?vsrid=expired", "GET", 410))
    }

    @Test fun authenticationRateLimitNetworkAndPostFailuresAreNotRetried() {
        val recovery = GoogleImageRecovery()
        listOf(400, 401, 403, 429, 500, 502, 503).forEach { assertNull(recovery.fallback(start, start, "GET", it)) }
        assertNull(recovery.fallback(start, start, "POST", 404))
        assertEquals(v3, recovery.fallback(start, start, "GET", 404))
    }

    @Test fun captchaLoginOtherSitesAndSubdomainsCannotTriggerImageReplay() {
        listOf("https://www.google.com/sorry/index", "https://accounts.google.com/signin", "https://consent.google.com/m",
            "https://www.google.com/preferences", "https://lens.google.com.evil.test/uploadbyurl", "https://evil.test/search",
            "https://user@lens.google.com/uploadbyurl", "https://lens.google.com:8443/uploadbyurl", "http://lens.google.com/uploadbyurl",
            "https://www.google.com/url?q=https%3A%2F%2Fevil.test").forEach {
            assertFalse(it, GoogleImageRoute.isImageFailure(start, it, "GET", 404))
        }
    }

    @Test fun malformedDuplicateAndUnsafeSourceParametersAreRejected() {
        listOf("https://lens.google.com.evil.test/uploadbyurl?url=$encoded", "https://user@lens.google.com/uploadbyurl?url=$encoded",
            "$start&url=$encoded", "https://lens.google.com/uploadbyurl?url=%ZZ", "https://lens.google.com/uploadbyurl?url",
            "https://lens.google.com/uploadbyurl?url=javascript%3Aalert(1)", "https://lens.google.com/uploadbyurl?url=file%3A%2F%2F%2Fprivate.jpg",
            "https://lens.google.com/uploadbyurl?url=https%3A%2F%2Fuser%40example.org%2Fx.jpg",
            "https://lens.google.com/uploadbyurl?url=https%3A%2F%2Fexample.org%2Fx%0A.jpg",
            "https://www.google.com/search?q=cat").forEach { assertNull(it, GoogleImageRoute.imageUrl(it)) }
    }

    @Test fun staleSourceCannotBeRecoveredAsANewTextOnlySearch() {
        assertFalse(GoogleImageRoute.isImageFailure("https://www.google.com/search?q=cat", start, "GET", 404))
        assertNull(GoogleImageRoute.alternate("https://www.google.com/search?q=cat"))
    }

    @Test fun laterTextSearchWithinAnImageWebViewDoesNotReplayItsCrop() {
        val recovery = GoogleImageRecovery()
        listOf("https://www.google.com/search?q=cat", "https://www.google.com/search?udm=26&q=cat",
            "https://lens.google.com/search?q=cat", "https://lens.google.com/v3/results",
            "https://www.google.com/search?vsrid=", "https://www.google.com/search?vsrid=%20",
            "https://www.google.com/search?q=vsrid%3Dexpired", "https://www.google.com/search?vsrid=%ZZ")
            .forEach { assertNull(it, recovery.fallback(start, it, "GET", 404)) }
        // Ignored text-search failures do not consume the one genuine recovery.
        assertEquals(v3, recovery.fallback(start, "https://www.google.com/search?vsrid=expired", "GET", 404))
    }

    @Test fun knownImageSessionMarkersPermitRecoveryAcrossGoogleResultRoutes() {
        listOf("https://www.google.com/search?vsrid=expired", "https://www.google.com/search?vsint=crop",
            "https://www.google.com/search?lns_vfs=d", "https://www.google.com/search?lns_mode=un",
            "https://lens.google.com/v3/results?vsrid=expired", "https://lens.google.com/search?vsint=crop")
            .forEach { assertTrue(it, GoogleImageRoute.isImageFailure(start, it, "GET", 410)) }
    }

    @Test fun httpErrorsAreNotMisreportedAsConnectionFailures() {
        assertTrue(BrowserFailure.httpMessage(404).contains("no longer available"))
        assertTrue(BrowserFailure.httpMessage(503).contains("temporarily unavailable"))
        assertTrue(BrowserFailure.httpMessage(429).contains("too many requests"))
        assertFalse(BrowserFailure.httpMessage(404).contains("connection"))
    }
}
