package com.plasticbuild.ripple

import android.net.Uri
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DirectImageUploadTest {
    @Test fun googleImageSearchUsesTheProviderUploadWithoutAPublicHost() {
        assertTrue(DirectUploadPolicy.prefersDirectUpload("Google"))
        listOf("Bing", "TinEye", "LocalAI", "Lumo").forEach { assertFalse(DirectUploadPolicy.prefersDirectUpload(it)) }
    }
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun desktopUploadPageKeepsActualChromiumVersionAndExcludesOtherSessions() {
        val mobile = "Mozilla/5.0 (Linux; Android 16; Device Build/TEST; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/145.0.7632.45 Mobile Safari/537.36"
        val desktop = DirectUploadPolicy.userAgent("Google", true, mobile)
        assertEquals("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.7632.45 Safari/537.36", desktop)
        assertEquals(mobile, DirectUploadPolicy.userAgent("Google", false, mobile))
        listOf("Bing", "TinEye", "Linked page", "Lumo").forEach {
            assertEquals(it, mobile, DirectUploadPolicy.userAgent(it, true, mobile))
        }
        assertEquals("Unknown browser", DirectUploadPolicy.userAgent("Google", true, "Unknown browser"))
    }

    @Test fun onlyTheObservedLensAppLauncherIsClassifiedAsAHandoff() {
        assertTrue(DirectUploadPolicy.googleLensAppHandoff("https://search.app.goo.gl/selected-link"))
        assertTrue(DirectUploadPolicy.googleLensAppHandoff("https://search.app.goo.gl:443/selected-link"))
        listOf("https://www.google.com/imghp", "https://lens.google.com/upload", "https://accounts.google.com/",
            "https://www.google.com/sorry/", "https://example.org/article", "https://search.app.goo.gl.evil.test/",
            "https://evil.test/search.app.goo.gl", "https://user@search.app.goo.gl/", "https://search.app.goo.gl:8443/")
            .forEach { assertFalse(it, DirectUploadPolicy.googleLensAppHandoff(it)) }
    }

    @Test fun trustedProviderOriginsAreExactHttpsHosts() {
        assertTrue(DirectUploadPolicy.allowedOrigin("Google", "https://lens.google.com/upload"))
        assertFalse(DirectUploadPolicy.allowedOrigin("Bing", "https://www.bing.com/images"))
        assertFalse(DirectUploadPolicy.allowedOrigin("TinEye", "https://tineye.com/"))
        listOf("http://tineye.com/", "https://tineye.com.evil.test/", "https://evil.test/tineye.com/",
            "https://tineye.com@evil.test/", "https://person@tineye.com/", "https://tineye.com:8443/",
            "https://tineye.com/captcha/", "https://tineye.com/cdn-cgi/challenge", "file:///tineye.com/")
            .forEach { assertFalse(it, DirectUploadPolicy.allowedOrigin("TinEye", it)) }
        assertFalse(DirectUploadPolicy.allowedOrigin("Google", "https://accounts.google.com/"))
        assertFalse(DirectUploadPolicy.allowedOrigin("Google", "https://www.google.com/sorry/index"))
        assertFalse(DirectUploadPolicy.allowedOrigin("Bing", "https://www.google.com/imghp"))
    }

    @Test fun authorizationExpiresAndCannotCrossProviderOrCropRevision() {
        fun eligible(engine: String = "Google", revision: Int = 2, time: Long = 1000) =
            DirectUploadPolicy.matches("Google", 2, 1000, engine, revision, "https://www.google.com/imghp", time)
        assertTrue(eligible())
        assertTrue(eligible(time = 1000 + DirectUploadPolicy.MAX_AGE_MS))
        assertFalse(eligible(time = 1001 + DirectUploadPolicy.MAX_AGE_MS))
        assertFalse(eligible(time = 999)); assertFalse(eligible(revision = 3)); assertFalse(eligible(engine = "Bing"))
    }

    @Test fun jpegIsOnlyOfferedToACompatibleFileInput() {
        assertTrue(DirectUploadPolicy.acceptsJpeg(emptyArray()))
        assertTrue(DirectUploadPolicy.acceptsJpeg(arrayOf("image/*")))
        assertTrue(DirectUploadPolicy.acceptsJpeg(arrayOf(".png, .jpg")))
        assertTrue(DirectUploadPolicy.acceptsJpeg(arrayOf("image/jpeg")))
        assertFalse(DirectUploadPolicy.acceptsJpeg(arrayOf("image/png")))
        assertFalse(DirectUploadPolicy.acceptsJpeg(arrayOf("application/pdf")))
    }

    @Test fun cropCanBeClaimedOnlyOnceAndClosingRemovesItsFile() {
        val file = File.createTempFile("crop-policy-", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())) }
        val uri = Uri.parse("content://${app.packageName}.fileprovider/search_upload/${file.name}")
        val token = DirectImageUpload("Google", 4, uri, file, SystemClock.elapsedRealtime(), "test")
        try {
            assertNull(token.consume("https://www.google.com/imghp", "Google", 5))
            assertTrue(token.isUploadForm("https://www.google.com/imghp"))
            assertEquals(uri, token.consume("https://www.google.com/imghp", "Google", 4))
            assertFalse(token.isUploadForm("https://www.google.com/imghp"))
            assertNull(token.consume("https://www.google.com/imghp", "Google", 4))
        } finally { token.close() }
        assertFalse(file.exists()); assertFalse(token.canOffer("https://www.google.com/imghp", "Google", 4))
    }

    @Test fun oversizedOrEmptyCropCannotBeSuppliedToWebView() {
        val file = File.createTempFile("crop-bounds-", ".jpg", app.cacheDir)
        val token = DirectImageUpload("Google", 1, Uri.EMPTY, file, SystemClock.elapsedRealtime(), "test")
        try {
            assertFalse(token.canOffer("https://www.google.com/imghp", "Google"))
            RandomAccessFile(file, "rw").use { it.setLength(4L * 1024 * 1024 + 1) }
            assertFalse(token.canOffer("https://www.google.com/imghp", "Google"))
        } finally { token.close() }
    }

    @Test fun untrustedPickerCannotReturnTheAppsOwnPrivateFileProvider() {
        val selected = Uri.parse("content://media/external/images/media/123")
        val malicious = Uri.parse("content://${app.packageName}.fileprovider/my_cache/private.json")
        val values = DirectUploadPolicy.safePickerUris(app, arrayOf(selected, malicious, Uri.parse("file:///etc/passwd")))
        assertArrayEquals(arrayOf(selected), values)
        assertNull(DirectUploadPolicy.safePickerUris(app, arrayOf(malicious)))
    }

    @Test fun automaticFileChoiceIsOneUseAndCannotCrossDocumentOrExpiry() {
        var time=100L
        val permit=GoogleDirectChooserPermit { time }
        val page="https://www.google.com/imghp"
        assertFalse(permit.claim(1,page))
        permit.arm(1,page)
        assertFalse(permit.claim(2,page))
        assertFalse(permit.claim(1,page))
        permit.arm(2,page)
        assertFalse(permit.claim(2,"https://evil.test/"))
        permit.arm(2,page); time+=5_001
        assertFalse(permit.claim(2,page))
        permit.arm(3,page)
        assertTrue(permit.claim(3,page)); assertFalse(permit.claim(3,page))
        permit.arm(4,page); permit.clear(); assertFalse(permit.claim(4,page))
    }

    @Test fun automatedTouchNeverGrantsKeyboardOrExternalNavigationAndRealInputCan() {
        val gate=CaptureBrowserInputGate()
        assertFalse(gate.permitted)
        gate.automatedInput()
        assertFalse(gate.permitted); assertTrue(gate.suppressNavigationGesture())
        gate.documentStarted()
        assertFalse(gate.permitted); assertTrue(gate.suppressNavigationGesture())
        gate.userInput()
        assertTrue(gate.permitted); assertFalse(gate.suppressNavigationGesture())
        gate.documentStarted(); assertFalse(gate.permitted)
        gate.automatedInput(); gate.documentStarted(); assertTrue(gate.suppressNavigationGesture())
        gate.userInput(); assertFalse(gate.suppressNavigationGesture())
    }

    @Test fun renderedControlMappingRejectsOffscreenAndResizeInconsistentCoordinates() {
        val point=GoogleDirectUploadPolicy.point(100.0,200.0,360.0,640.0,1080,1920)!!
        assertEquals(300f,point.x,0f); assertEquals(600f,point.y,0f)
        assertNull(GoogleDirectUploadPolicy.point(Double.NaN,1.0,360.0,640.0,1080,1920))
        assertNull(GoogleDirectUploadPolicy.point(360.0,1.0,360.0,640.0,1080,1920))
        assertNull(GoogleDirectUploadPolicy.point(1.0,1.0,360.0,640.0,1080,1000))
        assertNull(GoogleDirectUploadPolicy.point(1.0,1.0,0.0,640.0,1080,1920))
    }

    @Test fun completedSearchClassificationDoesNotTreatUploadOrVerificationAsResults() {
        assertTrue(GoogleDirectUploadPolicy.result("https://lens.google.com/v3/results?gsessionid=synthetic"))
        assertTrue(GoogleDirectUploadPolicy.result("https://www.google.com/search?vsrid=synthetic"))
        listOf("https://www.google.com/imghp","https://lens.google.com/v3/upload",
            "https://www.google.com/sorry/index","https://accounts.google.com/search","https://evil.test/search",
            "https://www.google.com/search?q=synthetic","https://lens.google.com/search?p=unverified-marker",
            "https://lens.google.com/v3/results?gsessionid=")
            .forEach { assertFalse(it,GoogleDirectUploadPolicy.result(it)) }
    }

}
