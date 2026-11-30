package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.DirectImageUpload
import com.plasticbuild.ripple.GoogleDirectChooserPermit
import com.plasticbuild.ripple.GoogleDirectUploadPolicy
import org.junit.Assume.assumeTrue
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.net.http.SslError
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.GoogleImageRoute
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real SearchBrowser/Chromium callback tests with every document/subresource intercepted.
 * Retry cases use synthetic 404 documents. Activation cases use local synthetic file inputs
 * and an explicitly opted-in offline emulator; no external image is uploaded or fetched.
 * This covers the browser callback contract, NOT CaptureScreen consent/uploader integration.
 */
@RunWith(AndroidJUnit4::class)
class SearchBrowserImageRetryInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun imageFailureUsesOneAlternateThenRetryDelegatesTheExactOriginalSourceOnce() {
        val source = "https://lens.google.com/uploadbyurl?url=https%3A%2F%2Flegacy-photo.invalid%2Fsynthetic-expiry-test.jpg&cs=1"
        val alternate = requireNotNull(GoogleImageRoute.alternate(source))
        val browser = Synthetic404Browser()
        val retries = CopyOnWriteArrayList<String>()
        val shown = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (shown.value) SearchBrowser(source, "Google", true, Modifier.fillMaxSize(),
                    onCreated = browser::interceptBeforeLoad, onDisposed = {},
                    onRetryImageSearch = { retries.add(it) })
                else Text("Browser disposed")
            }
        }
        try {
            compose.waitForIdle()
            // Never fabricate onReceivedHttpError in the test. Chromium must report both real
            // intercepted status codes through the wrapper, or this fails with useful evidence.
            await("Both intercepted imports must produce HTTP404 callbacks", browser) {
                browser.httpErrors.contains(source) && browser.httpErrors.contains(alternate) &&
                    browser.finished.contains(alternate)
            }
            assertEquals(listOf(source, alternate), browser.mainRequests.toList())
            assertEquals(listOf(404, 404), browser.httpStatuses.toList())
            diagnostic("image-before-retry", browser)
            compose.onNodeWithText("Retry", useUnmergedTree = true).performClick()
            await("The explicit Retry must invoke the parent callback", browser) { retries.size == 1 }
            drainBoundedCallbackWindow()
            assertEquals(listOf(source), retries.toList())
            assertEquals("The callback must replace browser reload/reimport, not accompany it",
                listOf(source, alternate), browser.mainRequests.toList())
        } catch (failure: Throwable) {
            diagnostic("image-failure", browser)
            throw failure
        } finally {
            compose.runOnUiThread { shown.value = false }
            compose.waitForIdle()
        }
    }

    @Test fun ordinaryTextSearch404ReloadsWithoutInvokingLegacyImageRefresh() {
        val source = "https://www.google.com/search?q=synthetic+text+retry+test"
        val browser = Synthetic404Browser()
        val retries = CopyOnWriteArrayList<String>()
        val shown = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (shown.value) SearchBrowser(source, "Google", true, Modifier.fillMaxSize(),
                    onCreated = browser::interceptBeforeLoad, onDisposed = {},
                    onRetryImageSearch = { retries.add(it) })
                else Text("Browser disposed")
            }
        }
        try {
            compose.waitForIdle()
            await("Text error document must actually finish", browser) {
                browser.httpErrors.size == 1 && browser.finished.contains(source)
            }
            assertEquals(listOf(source), browser.mainRequests.toList())
            diagnostic("text-before-retry", browser)
            compose.onNodeWithText("Retry", useUnmergedTree = true).performClick()
            await("Ordinary text Retry must reload its current document", browser) {
                browser.mainRequests.size == 2 && browser.httpErrors.size == 2 && browser.finished.size >= 2
            }
            drainBoundedCallbackWindow()
            assertEquals(listOf(source, source), browser.mainRequests.toList())
            assertEquals(listOf(404, 404), browser.httpStatuses.toList())
            assertTrue("Text search must never ask to upload an old image", retries.isEmpty())
        } catch (failure: Throwable) {
            diagnostic("text-failure", browser)
            throw failure
        } finally {
            compose.runOnUiThread { shown.value = false }
            compose.waitForIdle()
        }
    }

    @Test fun nativeTouchProvidesTrustedTransientActivationToTheRealFileChooser() = activationCase {
        val fixture = ActivationFixture(hidden = false)
        mountActivationWebView(fixture)
        activationAwait { fixture.bridge.ready.get() }
        activationJs("window.fixtureJsClick()")
        activationAwait { fixture.bridge.clicks.size == 1 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        assertEquals(ActivationClick(false, false), fixture.bridge.clicks.single())

        activationNativeTouch()
        activationAwait { fixture.chooserCalls.get() == 1 && fixture.bridge.clicks.size == 2 }
        assertEquals(ActivationClick(true, true), fixture.bridge.clicks.last())
        assertEquals(1, fixture.callbackDeliveries.get())
        assertEquals(0, fixture.deliveredFiles.get()) // Real chooser cancelled; no file/network work.
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun hiddenAndCoveredUploadControlsWaitThenTheRealChooserConsumesOneCrop() = activationCase {
        val fixture = ActivationFixture(hidden = true)
        val upload = activationUpload()
        mountActivationSearchBrowser(fixture, upload)
        activationAwait { fixture.bridge.ready.get() && fixture.commits.get() > 0 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        activationJs("window.fixtureStage(3)") // Visible input inside an aria-disabled ancestor.
        activationAwait { fixture.bridge.stage.get() == 3 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue(fixture.bridge.clicks.isEmpty())
        activationJs("window.fixtureStage(4)") // Pointer-visible geometry inside an opacity-zero ancestor.
        activationAwait { fixture.bridge.stage.get() == 4 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue(fixture.bridge.clicks.isEmpty())
        activationJs("window.fixtureStage(1)") // Visible input, but a topmost opaque cover.
        activationAwait { fixture.bridge.stage.get() == 1 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())

        activationJs("window.fixtureStage(2)")
        activationAwait { fixture.bridge.selections.get() == 1 }
        activationDrain()
        assertEquals(1, fixture.chooserCalls.get())
        assertEquals(1, fixture.callbackDeliveries.get())
        assertEquals(1, fixture.deliveredFiles.get())
        assertEquals(1, fixture.bridge.selectedCount.get())
        assertEquals("image/jpeg", fixture.bridge.selectedType.get())
        assertEquals(ActivationClick(true, true), fixture.bridge.clicks.single())
        assertTrue(!upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
        compose.onAllNodesWithText("Use selected area", useUnmergedTree = true)
            .fetchSemanticsNodes().also { assertTrue("Automatic owned crop must not open another app dialog", it.isEmpty()) }
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun retiredCropApprovalCannotStartAnAutomaticChooser() = activationCase {
        val fixture = ActivationFixture(hidden = true)
        val upload = activationUpload()
        val approved = mutableStateOf(true)
        mountActivationSearchBrowser(fixture, upload, approved = approved)
        activationAwait { fixture.bridge.ready.get() && fixture.commits.get() > 0 }
        compose.runOnUiThread { approved.value = false }
        activationJs("window.fixtureStage(2)")
        activationAwait { fixture.bridge.stage.get() == 2 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue(fixture.bridge.clicks.isEmpty())
        assertTrue(upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun pausedAutomationDoesNotReplayWhenItsSameViewResumes() = activationCase {
        val fixture = ActivationFixture(hidden = true)
        val upload = activationUpload()
        mountActivationSearchBrowser(fixture, upload)
        activationAwait { fixture.bridge.ready.get() && fixture.commits.get() > 0 }
        compose.runOnUiThread { activationOwner.registry.currentState = Lifecycle.State.STARTED }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        compose.runOnUiThread { activationOwner.registry.currentState = Lifecycle.State.RESUMED }
        activationJs("window.fixtureStage(2)")
        activationAwait { fixture.bridge.stage.get() == 2 }
        activationDrain()
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue(fixture.bridge.clicks.isEmpty())
        assertTrue(upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun chooserPermitRejectsStaleExpiredClearedAndDuplicateClaims() {
        var now = 100L
        val permit = GoogleDirectChooserPermit { now }
        permit.arm(1, ACTIVATION_GOOGLE_URL)
        assertTrue(!permit.claim(2, ACTIVATION_GOOGLE_URL))
        assertTrue(!permit.claim(1, ACTIVATION_GOOGLE_URL))
        permit.arm(1, ACTIVATION_GOOGLE_URL)
        assertTrue(!permit.claim(1, "https://www.google.com/search"))
        permit.arm(1, ACTIVATION_GOOGLE_URL)
        now += 5_001L
        assertTrue(!permit.claim(1, ACTIVATION_GOOGLE_URL))
        permit.arm(1, ACTIVATION_GOOGLE_URL)
        permit.clear()
        assertTrue(!permit.claim(1, ACTIVATION_GOOGLE_URL))
        permit.arm(1, ACTIVATION_GOOGLE_URL)
        assertTrue(permit.claim(1, ACTIVATION_GOOGLE_URL))
        assertTrue(!permit.claim(1, ACTIVATION_GOOGLE_URL))
    }

    @Test fun googleClearChromeResizeKeepsOneDocumentOneCropAndItsUserAgent() = activationCase {
        val fixture = ActivationFixture(hidden = false)
        val width = mutableStateOf(240.dp)
        val upload = activationUpload()
        mountActivationSearchBrowser(fixture, upload, width = width)
        activationAwait { fixture.bridge.selections.get() == 1 }
        val sameView = activationView
        val narrow = activationMetrics()
        var ua = ""
        compose.runOnUiThread {
            ua = requireNotNull(activationView).settings.userAgentString
            assertTrue(!requireNotNull(activationView).settings.useWideViewPort)
            assertTrue(!requireNotNull(activationView).settings.loadWithOverviewMode)
            width.value = 360.dp
        }
        activationAwait { activationNativeWidth() > narrow.getInt("nativeWidth") * 1.2 }
        activationFrame()
        val wide = activationMetrics()
        assertTrue(wide.getDouble("cssWidth") > narrow.getDouble("cssWidth") * 1.2)
        compose.runOnUiThread { width.value = 240.dp }
        activationAwait { kotlin.math.abs(activationNativeWidth() - narrow.getInt("nativeWidth")) <= 2 }
        activationFrame()
        val returned = activationMetrics()
        activationDrain()
        assertTrue(sameView === activationView)
        assertTrue(kotlin.math.abs(returned.getDouble("cssWidth") - narrow.getDouble("cssWidth")) <= 2)
        listOf(narrow, wide, returned).forEach { metrics ->
            assertTrue(metrics.getDouble("fontPx") >= 18)
            assertTrue(metrics.getDouble("scrollWidth") <= metrics.getDouble("cssWidth") + 2)
        }
        compose.runOnUiThread { assertEquals(ua, requireNotNull(activationView).settings.userAgentString) }
        assertEquals(1, fixture.mainRequests.get())
        assertEquals(1, fixture.chooserCalls.get())
        assertEquals(1, fixture.callbackDeliveries.get())
        assertEquals(1, fixture.bridge.selections.get())
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun resizeDuringPreparationUsesTheCurrentViewportForOneOwnedCrop() = activationCase {
        val fixture = ActivationFixture(hidden = true)
        val width = mutableStateOf(240.dp)
        val upload = activationUpload()
        mountActivationSearchBrowser(fixture, upload, width = width)
        activationAwait { fixture.bridge.ready.get() && fixture.commits.get() > 0 }
        activationFrame()
        val sameView = activationView
        val narrow = activationMetrics()
        var ua = ""
        compose.runOnUiThread { ua = requireNotNull(activationView).settings.userAgentString }
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue(fixture.bridge.clicks.isEmpty())
        assertTrue(upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))

        activationJs("""
            document.getElementById('upload').addEventListener('click',()=>{
              window.fixtureActivationViewport={width:visualViewport.width,height:visualViewport.height};
            },{once:true}); true;
        """.trimIndent())
        compose.runOnUiThread { width.value = 360.dp }
        activationAwait { activationNativeWidth() > narrow.getInt("nativeWidth") * 1.2 }
        // Native relayout is current; do not wait for Chromium's visual viewport before revealing.
        activationJs("window.fixtureStage(2)")
        activationAwait { fixture.bridge.selections.get() == 1 }
        activationFrame()
        val wide = activationMetrics()
        assertTrue(wide.getDouble("cssWidth") > narrow.getDouble("cssWidth") * 1.2)
        val activated = JSONObject(activationJs("window.fixtureActivationViewport"))
        assertTrue(activated.getDouble("width") > narrow.getDouble("cssWidth") * 1.2)
        assertTrue(kotlin.math.abs(activated.getDouble("width") - wide.getDouble("cssWidth")) <= 2)
        activationDrain()
        assertTrue(sameView === activationView)
        compose.runOnUiThread { assertEquals(ua, requireNotNull(activationView).settings.userAgentString) }
        assertEquals(1, fixture.mainRequests.get())
        assertEquals(1, fixture.chooserCalls.get())
        assertEquals(1, fixture.callbackDeliveries.get())
        assertEquals(1, fixture.deliveredFiles.get())
        assertEquals(1, fixture.bridge.selectedCount.get())
        assertEquals(ActivationClick(true, true), fixture.bridge.clicks.single())
        assertTrue(!upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun delayedAutofocusCannotCreateNativeInputUntilAGenuineEditGesture() = activationCase {
        val fixture = ActivationFixture(hidden = false)
        val upload = activationUpload()
        mountActivationSearchBrowser(fixture, upload)
        activationAwait { fixture.bridge.selections.get() == 1 }
        assertEquals(ActivationClick(true, true), fixture.bridge.clicks.single())
        // Same-document synthetic results: no navigation, provider request or form submission.
        activationJs("""
            (() => {
              const editor=document.createElement('input');
              editor.id='fixture-edit'; editor.type='text'; editor.autofocus=true;
              editor.setAttribute('aria-label','Synthetic native edit');
              editor.style.cssText='display:block;width:100%;height:56px;font:18px sans-serif';
              document.body.prepend(editor);
              window.fixtureRect=()=>{const r=editor.getBoundingClientRect(),v=visualViewport;
                return {x:r.left+r.width/2-v.offsetLeft,y:r.top+r.height/2-v.offsetTop,vw:v.width,vh:v.height}};
              editor.addEventListener('pointerdown',()=>window.RippleActivationFixture.stage(3));
              history.replaceState(null,'','/search?vsrid=synthetic-fixture');
              setTimeout(()=>{editor.focus({preventScroll:true});window.RippleActivationFixture.stage(4)},150);
              return true;
            })();
        """.trimIndent())
        activationAwait { fixture.bridge.stage.get() == 4 }
        activationFrame()
        assertEquals("true", activationJs("document.activeElement===document.getElementById('fixture-edit')"))
        compose.runOnUiThread {
            val view = requireNotNull(activationView)
            assertTrue("Delayed page autofocus must not expose an editor", !view.onCheckIsTextEditor())
            assertTrue("Generated upload touch must not grant a native input connection",
                view.onCreateInputConnection(android.view.inputmethod.EditorInfo()) == null)
        }
        activationAwait {
            compose.onAllNodesWithText("Preparing Google image search\u2026", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText("Searching selected area\u2026", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        // Public native touch reaches the now-interactive text field; JS never sets its value.
        activationNativeTouch()
        activationAwait { fixture.bridge.stage.get() == 3 }
        val connection = AtomicReference<android.view.inputmethod.InputConnection?>()
        try {
            activationAwait {
                compose.runOnUiThread {
                    val view = requireNotNull(activationView)
                    if (view.onCheckIsTextEditor())
                        connection.set(view.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                }
                connection.get() != null
            }
            compose.runOnUiThread {
                assertTrue("Genuine editing must accept native text", requireNotNull(connection.get()).commitText("fixture edit", 1))
            }
            activationAwait {
                JSONObject(activationJs("({value:document.getElementById('fixture-edit').value})")).getString("value") == "fixture edit"
            }
            assertEquals(1, fixture.mainRequests.get())
            assertEquals(1, fixture.chooserCalls.get())
            assertEquals(1, fixture.callbackDeliveries.get())
            assertEquals(1, fixture.bridge.selections.get())
            assertTrue(fixture.failures.isEmpty())
        } finally {
            compose.runOnUiThread { connection.getAndSet(null)?.closeConnection() }
        }
    }

    @Test fun plainWrappedUploadLinkStartsOneTrustedChooserWithoutGrantingNativeInput() = activationCase {
        val fixture = ActivationFixture(hidden = true)
        val upload = activationUpload()
        mountActivationSearchBrowser(fixture, upload)
        activationAwait { fixture.bridge.ready.get() && fixture.commits.get() > 0 }
        assertEquals(0, fixture.chooserCalls.get())
        activationJs("""
            (() => {
              const input=document.getElementById('upload'), control=document.getElementById('control');
              control.style.width='90px';
              const link=document.createElement('a'); link.id='plain-upload'; link.href='#';
              link.style.cssText='font:20px sans-serif;white-space:normal';
              link.innerHTML='<span>upload a file</span>';
              link.addEventListener('click',e=>{
                e.preventDefault();
                window.fixtureUploadLinkClick={trusted:e.isTrusted,active:!!navigator.userActivation?.isActive,rects:link.getClientRects().length};
                input.click();
              });
              control.append(link); return true;
            })();
        """.trimIndent())
        activationAwait { fixture.bridge.selections.get() == 1 }
        val clicked = JSONObject(activationJs("window.fixtureUploadLinkClick"))
        assertTrue("The wrapped link must receive real native activation", clicked.getBoolean("trusted"))
        assertTrue(clicked.getBoolean("active"))
        assertTrue("Exercise separate inline hit regions", clicked.getInt("rects") > 1)
        // The page's input.click() inherits that real activation; it is not itself a trusted event.
        assertEquals(ActivationClick(false, true), fixture.bridge.clicks.single())
        assertEquals(1, fixture.mainRequests.get())
        assertEquals(1, fixture.chooserCalls.get())
        assertEquals(1, fixture.callbackDeliveries.get())
        assertEquals(1, fixture.deliveredFiles.get())
        assertEquals(1, fixture.bridge.selectedCount.get())
        assertTrue(!upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
        compose.runOnUiThread {
            val view = requireNotNull(activationView)
            assertTrue(!view.onCheckIsTextEditor())
            assertTrue(view.onCreateInputConnection(android.view.inputmethod.EditorInfo()) == null)
        }
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun overflowCurrentViewportMeasuresPaintedScaleAcrossOneDocumentWidthCycle() =
        overflowViewportCase(wide = false)

    @Test fun overflowWideViewportMeasuresPaintedScaleAcrossOneDocumentWidthCycle() =
        overflowViewportCase(wide = true)

    @Test fun ownedGoogleScaleContinuityPreservesFirstResizeAndNativePinch() = activationCase {
        val fixture = OverflowFixture()
        val upload = activationUpload()
        val width = mutableStateOf(240.dp)
        compose.runOnUiThread {
            activationOwner = ActivationOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
            activationMounted.value = true
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides activationOwner) {
                MaterialTheme {
                    if (activationMounted.value) Box(Modifier.fillMaxSize()) {
                        SearchBrowser(ACTIVATION_GOOGLE_URL, "Google", true, Modifier.width(width.value).height(480.dp),
                            clearChrome = true, directUpload = upload, canSubmitDirectUpload = { false },
                            onCreated = { view -> activationView = view; fixture.install(view) },
                            onDisposed = { view -> if (activationView === view) activationView = null })
                    } else Text("Continuity fixture retired")
                }
            }
        }
        activationAwait { fixture.commits.get() > 0 && activationNativeWidth() > 0 }
        val original = requireNotNull(activationView)
        var userAgent = ""
        compose.runOnUiThread {
            assertTrue(!original.settings.useWideViewPort && !original.settings.loadWithOverviewMode)
            userAgent = original.settings.userAgentString
            assertEquals(com.plasticbuild.ripple.DirectUploadPolicy.userAgent("Google", true,
                WebSettings.getDefaultUserAgent(original.context)), userAgent)
        }
        val initial = overflowPaintedMetrics(false, 0)
        assertTrue(initial.getDouble("scrollWidth") >= 1200 && initial.getDouble("cssWidth") < initial.getDouble("scrollWidth"))
        // No scale getter or initial onScaleChanged callback is required before this FIRST shrink.
        compose.runOnUiThread { width.value = 192.dp }
        activationAwait { activationNativeWidth() < initial.getInt("nativeWidth") * .9 }
        val firstShrink = overflowPaintedMetrics(false, 1)
        overflowAssertReadingSize(initial, firstShrink)
        activationDrain()
        overflowAssertReadingSize(firstShrink, overflowPaintedMetrics(false, 1)) // Settled state must not oscillate.
        compose.runOnUiThread { width.value = 240.dp }
        activationAwait { kotlin.math.abs(activationNativeWidth() - initial.getInt("nativeWidth")) <= 2 }
        overflowAssertReadingSize(initial, overflowPaintedMetrics(false, 2))

        // This is a real native two-pointer touchscreen gesture. SearchBrowser's generatedTouch remains false.
        val beforePinchCallbacks = fixture.scaleCallbacks.get()
        overflowNativePinchOut(original)
        activationAwait { fixture.scaleCallbacks.get() > beforePinchCallbacks &&
            (fixture.actualCallbackScale.get()?.let { it.isFinite() && it > 0f } == true) &&
            JSONObject(activationJs("window.overflowMetrics()")).getDouble("cssWidth") < initial.getDouble("cssWidth") * .9 }
        val manual = overflowPaintedMetrics(false, 3)
        assertTrue("Actual native pinch must enlarge the physical synthetic marker",
            manual.getDouble("paintedScale") > initial.getDouble("paintedScale") * 1.1)
        activationDrain() // Outlast the bounded genuine-input callback attribution before any new width/programmatic zoom.
        // The real pinch callback and physical growth above establish the actual sample/target.
        // Arm only now: a native width layout may omit SCALE, but still owns a post-super fence.
        compose.runOnUiThread {
            fixture.forceHeightsAtNextNarrowWidth(original, (initial.getInt("nativeWidth") * .9).toInt())
            width.value = 192.dp
        }
        activationAwait { activationNativeWidth() < initial.getInt("nativeWidth") * .9 }
        val manualShrink = overflowPaintedMetrics(false, 1)
        assertEquals("Both owned height relayouts must have occurred before the physical oracle", 2,
            fixture.forcedHeightRelayouts.get())
        overflowAssertReadingSize(manual, manualShrink)
        compose.runOnUiThread { width.value = 240.dp }
        activationAwait { kotlin.math.abs(activationNativeWidth() - initial.getInt("nativeWidth")) <= 2 }
        overflowAssertReadingSize(manual, overflowPaintedMetrics(false, 2))

        // Finish the prior resize's original two-second ticket window before this unrelated clamp phase.
        // Stable pixels alone do not prove a callback-waiting ticket has retired.
        val resizeWindowObservedAt = SystemClock.uptimeMillis()
        compose.waitUntil(3_000) { SystemClock.uptimeMillis() - resizeWindowObservedAt >= 2_100L }
        overflowAssertReadingSize(manual, overflowPaintedMetrics(false, 2))

        // Programmatic clamping is not a genuine pinch and must not overwrite the learned manual reading size.
        compose.runOnUiThread { original.zoomBy(.02f) }
        activationAwait { JSONObject(activationJs("window.overflowMetrics()")).getDouble("cssWidth") > manual.getDouble("cssWidth") * 1.1 }
        val clamped = overflowPaintedMetrics(false, 4)
        assertTrue("Native minimum clamp is observed, without assuming its exact target",
            clamped.getDouble("paintedScale").isFinite() && clamped.getDouble("paintedScale") > 0 &&
                clamped.getDouble("paintedScale") < manual.getDouble("paintedScale"))
        compose.runOnUiThread { width.value = 192.dp }
        activationAwait { activationNativeWidth() < initial.getInt("nativeWidth") * .9 }
        overflowAssertReadingSize(manual, overflowPaintedMetrics(false, 1))
        compose.runOnUiThread { width.value = 240.dp }
        activationAwait { kotlin.math.abs(activationNativeWidth() - initial.getInt("nativeWidth")) <= 2 }
        overflowAssertReadingSize(manual, overflowPaintedMetrics(false, 2))
        activationDrain()
        overflowAssertReadingSize(manual, overflowPaintedMetrics(false, 2))
        assertTrue(original === activationView)
        compose.runOnUiThread {
            assertEquals(userAgent, original.settings.userAgentString)
            assertTrue(!original.settings.useWideViewPort && !original.settings.loadWithOverviewMode)
            activationMounted.value = false
        }
        activationAwait { activationView == null }
        activationDrain()
        assertEquals(1, fixture.mainRequests.get())
        assertEquals(0, fixture.unexpectedRequests.get())
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue("The denied synthetic crop must remain unconsumed", upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
    }

    private fun overflowAssertReadingSize(expected: JSONObject, observed: JSONObject) {
        assertEquals("This comparison is explicitly at the same native density", expected.getInt("densityDpi"), observed.getInt("densityDpi"))
        val expectedPixels = expected.getInt("paintedPixels").toDouble()
        assertEquals("A width roundtrip must preserve actual physical marker reading size",
            expectedPixels, observed.getInt("paintedPixels").toDouble(), maxOf(4.0, expectedPixels * .06))
    }

    private fun overflowNativePinchOut(view: WebView) {
        val completed = CountDownLatch(1)
        val active = AtomicBoolean(true)
        val finished = AtomicBoolean(false)
        val failure = AtomicReference<Throwable>()
        var pending: Runnable? = null
        try {
            compose.runOnUiThread {
                assertTrue(activationView === view && view.isAttachedToWindow && view.isShown)
                val width = view.width
                val height = view.height
                val downAt = SystemClock.uptimeMillis()
                val actions = intArrayOf(MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    *IntArray(8) { MotionEvent.ACTION_MOVE },
                    MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), MotionEvent.ACTION_UP)
                var index = 0
                lateinit var step: Runnable
                step = Runnable {
                    if (!active.get()) return@Runnable
                    try {
                        assertTrue(activationView === view && view.isAttachedToWindow && view.isShown &&
                            width == view.width && height == view.height &&
                            activationOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                        val action = actions[index]
                        val count = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) 1 else 2
                        val fraction = ((index - 1).coerceIn(0, 8) / 8f)
                        val halfSpan = width * (.09f + .24f * fraction)
                        val properties = Array(count) { id -> MotionEvent.PointerProperties().apply {
                            this.id = id; toolType = MotionEvent.TOOL_TYPE_FINGER
                        } }
                        val coordinates = Array(count) { id -> MotionEvent.PointerCoords().apply {
                            x = width * .5f + if (id == 0) -halfSpan else halfSpan
                            y = height * .45f; size = 1f
                            pressure = if (action == MotionEvent.ACTION_UP ||
                                ((action and MotionEvent.ACTION_MASK) == MotionEvent.ACTION_POINTER_UP && id == 1)) 0f else 1f
                        } }
                        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, count, properties, coordinates,
                            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { assertTrue("The owned WebView must handle the native pinch event", view.dispatchTouchEvent(event)) }
                        finally { event.recycle() }
                        index++
                        if (index == actions.size) {
                            activationPendingUp = null; pending = null; finished.set(true); completed.countDown()
                        } else {
                            pending = step; activationPendingUp = step
                            assertTrue(view.postDelayed(step, 32L))
                        }
                    } catch (problem: Throwable) { failure.set(problem); completed.countDown() }
                }
                pending = step; activationPendingUp = step
                step.run()
            }
            assertTrue("The bounded native pinch must finish", completed.await(3, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Owned native pinch failed", it) }
            assertTrue(finished.get())
        } finally {
            active.set(false)
            compose.runOnUiThread {
                pending?.let { view.removeCallbacks(it) }
                if (activationPendingUp === pending) activationPendingUp = null
                if (!finished.get() && activationView === view && view.isAttachedToWindow) {
                    val now = SystemClock.uptimeMillis()
                    MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0).let {
                        try { view.dispatchTouchEvent(it) } finally { it.recycle() }
                    }
                }
            }
        }
    }

    private fun overflowViewportCase(wide: Boolean) = activationCase {
        val fixture = OverflowFixture()
        val upload = activationUpload() // Owned synthetic JPEG; no submission permission.
        val width = mutableStateOf(240.dp)
        compose.runOnUiThread {
            activationOwner = ActivationOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
            activationMounted.value = true
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides activationOwner) {
                MaterialTheme {
                    if (activationMounted.value) Box(Modifier.fillMaxSize()) {
                        SearchBrowser(ACTIVATION_GOOGLE_URL, "Google", true, Modifier.width(width.value).height(480.dp),
                            clearChrome = true, directUpload = upload, canSubmitDirectUpload = { false },
                            onCreated = { view ->
                                activationView = view
                                // Test-only documented mode comparison, configured before the first load.
                                view.settings.useWideViewPort = wide
                                view.settings.loadWithOverviewMode = false
                                fixture.install(view)
                            }, onDisposed = { view -> if (activationView === view) activationView = null })
                    } else Text("Overflow fixture retired")
                }
            }
        }
        activationAwait { fixture.commits.get() > 0 && activationNativeWidth() > 0 }
        activationFrame()
        val original = activationView
        val initial = overflowPaintedMetrics(wide, 0)
        assertTrue(initial.getDouble("scrollWidth") >= 1200)
        assertTrue(initial.getDouble("cssWidth") < initial.getDouble("scrollWidth"))
        var ua = ""
        compose.runOnUiThread {
            val view = requireNotNull(activationView)
            ua = view.settings.userAgentString
            val defaultUa = WebSettings.getDefaultUserAgent(view.context)
            val expectedUa = com.plasticbuild.ripple.DirectUploadPolicy.userAgent("Google", true, defaultUa)
            assertTrue("This fixture must exercise the production desktop upload-session UA", expectedUa != defaultUa)
            assertEquals(expectedUa, ua)
            // Programmatic native zoom, not a claim of a real pinch gesture.
            view.zoomBy(1.25f)
        }
        activationAwait { JSONObject(activationJs("window.overflowMetrics()")).getDouble("cssWidth") < initial.getDouble("cssWidth") * .98 }
        activationDrain()
        val zoomed = overflowPaintedMetrics(wide, 1)
        compose.runOnUiThread { width.value = 360.dp }
        activationAwait { activationNativeWidth() > initial.getInt("nativeWidth") * 1.2 }
        activationDrain()
        overflowPaintedMetrics(wide, 2)
        compose.runOnUiThread { width.value = 240.dp }
        activationAwait { kotlin.math.abs(activationNativeWidth() - initial.getInt("nativeWidth")) <= 2 }
        activationDrain()
        overflowPaintedMetrics(wide, 3)
        // Observe the documented clamp; neither request an inverse correction nor retry it.
        compose.runOnUiThread { requireNotNull(activationView).zoomBy(.02f) }
        activationDrain()
        val clamped = overflowPaintedMetrics(wide, 4)
        assertTrue(clamped.getDouble("paintedScale") > 0)
        assertTrue(zoomed.getDouble("paintedScale") > initial.getDouble("paintedScale") * 1.05)
        assertTrue(original === activationView)
        compose.runOnUiThread {
            val view = requireNotNull(activationView)
            assertEquals(ua, view.settings.userAgentString)
            assertTrue(!view.onCheckIsTextEditor())
            assertTrue(view.onCreateInputConnection(android.view.inputmethod.EditorInfo()) == null)
            activationMounted.value = false
        }
        activationAwait { activationView == null }
        activationDrain()
        assertEquals(1, fixture.mainRequests.get())
        assertEquals(0, fixture.unexpectedRequests.get())
        assertEquals(0, fixture.chooserCalls.get())
        assertTrue("Denied submission must leave the owned crop token unconsumed", upload.canOffer(ACTIVATION_GOOGLE_URL, "Google"))
    }

    private fun overflowPaintedMetrics(wide: Boolean, phase: Int): JSONObject {
        // This function is reachable only in the opted-in, network-disabled, intercepted fixture.
        val view = requireNotNull(activationView)
        val deadline = SystemClock.elapsedRealtime() + 6_000L
        var previous: JSONObject? = null
        var last: JSONObject? = null
        repeat(6) { index ->
            val metrics = overflowMetricsSnapshot(view, deadline)
            overflowCommittedFrame(view, deadline)
            val location = IntArray(2)
            var nativeWidth = 0
            var nativeHeight = 0
            var density = 0
            var asyncScale = 0f
            var window: android.view.Window? = null
            compose.runOnUiThread {
                assertTrue(activationView === view && view.isAttachedToWindow && view.isShown)
                view.getLocationInWindow(location)
                nativeWidth = view.width; nativeHeight = view.height
                density = view.resources.configuration.densityDpi
                @Suppress("DEPRECATION")
                asyncScale = view.scale
                var context = view.context
                while (context is android.content.ContextWrapper && context !is android.app.Activity)
                    context = context.baseContext
                window = (context as? android.app.Activity)?.window
                val decor = requireNotNull(window).decorView
                assertTrue(nativeWidth in 1..8192 && nativeHeight in 1..8192 && nativeWidth.toLong() * nativeHeight <= 20_000_000L)
                assertTrue(location[0] >= 0 && location[1] >= 0 &&
                    location[0] + nativeWidth <= decor.width && location[1] + nativeHeight <= decor.height)
            }
            val cssWidth = metrics.getDouble("cssWidth")
            val markerWidth = metrics.getDouble("markerWidth")
            val markerHeight = metrics.getDouble("markerHeight")
            val markerY = metrics.getDouble("markerY")
            assertTrue(cssWidth.isFinite() && cssWidth > 0 && markerWidth.isFinite() && markerWidth > 0 &&
                markerHeight.isFinite() && markerHeight > 0 && markerY.isFinite())
            val ratio = nativeWidth / cssWidth
            val expected = markerWidth * ratio
            val row = ((markerY + markerHeight / 2) * ratio).toInt()
            assertTrue(row in 0 until nativeHeight)
            val bitmap = Bitmap.createBitmap(nativeWidth, nativeHeight, Bitmap.Config.ARGB_8888)
            val copied = CountDownLatch(1)
            val copyResult = AtomicInteger(-1)
            val abandoned = AtomicBoolean(false)
            var requested = false
            val recycled = AtomicBoolean(false)
            fun recycleOnce() { if (recycled.compareAndSet(false, true)) bitmap.recycle() }
            try {
                compose.runOnUiThread {
                    assertTrue(activationView === view && view.isAttachedToWindow)
                    android.view.PixelCopy.request(requireNotNull(window),
                        android.graphics.Rect(location[0], location[1], location[0] + nativeWidth, location[1] + nativeHeight),
                        bitmap, { result ->
                            copyResult.set(result)
                            copied.countDown()
                            if (abandoned.get()) recycleOnce()
                        }, android.os.Handler(Looper.getMainLooper()))
                    requested = true
                }
                if (!copied.await(overflowRemaining(deadline), TimeUnit.MILLISECONDS)) {
                    android.util.Log.i("RippleScaleFixture", "captureWide=${if(wide)1 else 0} phase=$phase attempt=${index + 1} " +
                        "copyResult=-1 stable=0 pixelGeometryMatches=0")
                    throw AssertionError("Bounded owned-window pixel copy must finish")
                }
                if (copyResult.get() != android.view.PixelCopy.SUCCESS)
                    android.util.Log.i("RippleScaleFixture", "captureWide=${if(wide)1 else 0} phase=$phase attempt=${index + 1} " +
                        "copyResult=${copyResult.get()} stable=0 pixelGeometryMatches=0")
                assertEquals("Owned-window PixelCopy must succeed", android.view.PixelCopy.SUCCESS, copyResult.get())
                val after = overflowMetricsSnapshot(view, deadline)
                var nativeStable = false
                compose.runOnUiThread {
                    val afterLocation = IntArray(2)
                    view.getLocationInWindow(afterLocation)
                    nativeStable = activationView === view && view.isAttachedToWindow && view.isShown &&
                        nativeWidth == view.width && nativeHeight == view.height && density == view.resources.configuration.densityDpi && location.contentEquals(afterLocation)
                }
                val stable = nativeStable && listOf("cssWidth", "markerWidth", "markerHeight", "markerY", "visualScale")
                    .all { kotlin.math.abs(metrics.getDouble(it) - after.getDouble(it)) <= .01 }
                var painted = 0
                for (x in 0 until nativeWidth) {
                    val pixel = bitmap.getPixel(x, row)
                    if (android.graphics.Color.red(pixel) > 220 && android.graphics.Color.green(pixel) < 40 && android.graphics.Color.blue(pixel) > 220) painted++
                }
                val matches = painted > 2 && kotlin.math.abs(painted - expected) <= maxOf(4.0, expected * .06)
                metrics.put("nativeWidth", nativeWidth); metrics.put("nativeHeight", nativeHeight); metrics.put("densityDpi", density)
                metrics.put("paintedPixels", painted); metrics.put("paintedScale", painted / markerWidth)
                metrics.put("asyncGetterScale", asyncScale.toDouble())
                // Emit failures as well as successes; fixed synthetic metadata only, never image/page/user data.
                android.util.Log.i("RippleScaleFixture", "wide=${if(wide)1 else 0} phase=$phase w=$nativeWidth h=$nativeHeight dpi=$density " +
                    "paintedPx=$painted expectedPx=$expected cssWidth=$cssWidth scrollWidth=${metrics.getDouble("scrollWidth")} " +
                    "visualScale=${metrics.getDouble("visualScale")} asyncGetterScale=$asyncScale")
                android.util.Log.i("RippleScaleFixture", "captureWide=${if(wide)1 else 0} phase=$phase attempt=${index + 1} " +
                    "copyResult=${copyResult.get()} stable=${if(stable)1 else 0} pixelGeometryMatches=${if(matches)1 else 0}")
                last = metrics
                val prior = previous
                val settled = stable && matches && prior != null &&
                    prior.getInt("nativeWidth") == nativeWidth && prior.getInt("nativeHeight") == nativeHeight &&
                    kotlin.math.abs(prior.getDouble("cssWidth") - cssWidth) <= .01 &&
                    kotlin.math.abs(prior.getInt("paintedPixels") - painted) <= 2
                if (settled) return metrics
                previous = if (stable && matches) metrics else null
            } finally {
                // PixelCopy owns its destination until its callback. A late callback recycles an abandoned destination.
                if (!requested || copied.count == 0L) recycleOnce()
                else {
                    abandoned.set(true)
                    if (copied.count == 0L) recycleOnce()
                }
            }
        }
        throw AssertionError("Actual native pixels must agree with synthetic CSS/native geometry in two stable bounded captures; " +
            "painted=${last?.optInt("paintedPixels")} cssWidth=${last?.optDouble("cssWidth")}")
    }

    private fun overflowRemaining(deadline: Long): Long = (deadline - SystemClock.elapsedRealtime()).also {
        assertTrue("Bounded synthetic paint observation must finish within six seconds", it > 0)
    }

    private fun overflowMetricsSnapshot(view: WebView, deadline: Long): JSONObject {
        val result = AtomicReference<String>()
        val delivered = CountDownLatch(1)
        val active = AtomicBoolean(true)
        try {
            compose.runOnUiThread {
                assertTrue(activationView === view && view.isAttachedToWindow)
                view.evaluateJavascript("window.overflowMetrics()") {
                    if (active.get()) { result.set(it); delivered.countDown() }
                }
            }
            assertTrue("Owned synthetic DOM snapshot must complete", delivered.await(overflowRemaining(deadline), TimeUnit.MILLISECONDS))
            return JSONObject(requireNotNull(result.get()))
        } finally { active.set(false) }
    }

    private fun overflowCommittedFrame(view: WebView, deadline: Long) {
        val committed = CountDownLatch(1)
        val active = AtomicBoolean(true)
        val eligible = AtomicBoolean(false)
        var observer: android.view.ViewTreeObserver? = null
        val callback = Runnable { if (active.get()) committed.countDown() }
        try {
            compose.runOnUiThread {
                assertTrue(activationView === view && view.isAttachedToWindow && view.isShown && view.isHardwareAccelerated)
                view.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (!active.get()) return
                        val current = view.viewTreeObserver
                        if (activationView !== view || !view.isAttachedToWindow || !view.isShown || !current.isAlive) {
                            committed.countDown(); return
                        }
                        observer = current
                        eligible.set(true)
                        current.registerFrameCommitCallback(callback)
                        view.invalidate() // VisualStateCallback promises the NEXT draw, not an already committed frame.
                    }
                })
            }
            assertTrue("Owned synthetic DOM must reach a committed hardware frame", committed.await(overflowRemaining(deadline), TimeUnit.MILLISECONDS))
            assertTrue("The same visible fixture must own the committed frame", eligible.get())
        } finally {
            active.set(false)
            compose.runOnUiThread { observer?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(callback) }
        }
    }

    private class OverflowFixture {
        val mainRequests = AtomicInteger()
        val unexpectedRequests = AtomicInteger()
        val commits = AtomicInteger()
        val chooserCalls = AtomicInteger()
        val scaleCallbacks = AtomicInteger()
        val actualCallbackScale = AtomicReference<Float>()
        val forcedHeightRelayouts = AtomicInteger()
        fun forceHeightsAtNextNarrowWidth(view: WebView, belowWidth: Int) {
            check(belowWidth > 0 && forcedHeightRelayouts.get() == 0)
            lateinit var listener: android.view.View.OnLayoutChangeListener
            listener = android.view.View.OnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
                val width = right - left
                if (width > 0 && width != oldRight - oldLeft && width < belowWidth) {
                    // Retire BEFORE recursive layouts. Native onSizeChanged has queued its fence;
                    // posted UI work cannot run inside this synchronous width-layout callback.
                    v.removeOnLayoutChangeListener(listener)
                    repeat(2) {
                        val previousHeight = v.height
                        check(previousHeight > 16 && v.width == width)
                        v.layout(v.left, v.top, v.right, v.bottom - 8)
                        check(v.height == previousHeight - 8 && v.width == width)
                        forcedHeightRelayouts.incrementAndGet()
                    }
                }
            }
            view.addOnLayoutChangeListener(listener)
        }
        fun install(view: WebView) {
            val client = view.webViewClient
            view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse {
                    if (request.isForMainFrame) mainRequests.incrementAndGet()
                    return response(request.url.toString())
                }
                @Suppress("DEPRECATION") override fun shouldInterceptRequest(v: WebView, url: String) = response(url)
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) = true
                override fun onPageStarted(v: WebView, url: String?, icon: Bitmap?) { client.onPageStarted(v, url, icon) }
                override fun onPageCommitVisible(v: WebView, url: String?) { client.onPageCommitVisible(v, url); commits.incrementAndGet() }
                override fun onPageFinished(v: WebView, url: String?) { client.onPageFinished(v, url) }
                override fun onScaleChanged(v: WebView, old: Float, current: Float) { client.onScaleChanged(v, old, current); actualCallbackScale.set(current); scaleCallbacks.incrementAndGet() }
                override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) { unexpectedRequests.incrementAndGet(); handler.cancel() }
                override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                    unexpectedRequests.incrementAndGet(); return client.onRenderProcessGone(v, detail)
                }
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(v: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    chooserCalls.incrementAndGet(); callback.onReceiveValue(null); return true
                }
            }
        }
        private fun response(url: String): WebResourceResponse {
            val entry = url == ACTIVATION_GOOGLE_URL
            if (!entry) unexpectedRequests.incrementAndGet()
            val body = if (entry) """
                <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
                <style>html,body{margin:0;background:white}#overflow{width:1200px;height:1600px;background:white}
                #marker{position:absolute;width:32px;height:24px;background:rgb(255,0,255);z-index:10}</style></head>
                <body><div id="overflow"></div><div id="marker"></div><script>
                window.overflowMetrics=()=>{const v=visualViewport,m=document.getElementById('marker');
                  m.style.left=(scrollX+v.offsetLeft+8)+'px';m.style.top=(scrollY+v.offsetTop+8)+'px';
                  const r=m.getBoundingClientRect();return {cssWidth:v.width,visualScale:v.scale,
                    scrollWidth:document.scrollingElement.scrollWidth,markerWidth:r.width,markerHeight:r.height,
                    markerY:r.top-v.offsetTop}};
                </script></body></html>
            """.trimIndent() else "Synthetic overflow fixture rejects other requests."
            return WebResourceResponse(if(entry)"text/html" else "text/plain", "UTF-8", if(entry)200 else 404,
                if(entry)"OK" else "Not Found", mapOf("Cache-Control" to "no-store", "Content-Security-Policy" to
                    "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; form-action 'none'; frame-src 'none'"),
                ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
        }
    }

    private val activationMounted = mutableStateOf(false)
    @Volatile private var activationView: WebView? = null
    private var activationPendingUp: Runnable? = null
    private lateinit var activationOwner: ActivationOwner
    private val activationUploads = mutableListOf<DirectImageUpload>()
    private val activationFiles = mutableListOf<File>()

    private fun activationCase(block: () -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Opt in only on a network-disabled synthetic fixture emulator",
            InstrumentationRegistry.getArguments().getString("directPreparationOffline") == "true")
        assumeTrue("The fixture never changes network settings; disable networking before execution",
            context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        try { block() }
        finally {
            compose.runOnUiThread {
                activationPendingUp?.let { activationView?.removeCallbacks(it) }
                activationPendingUp = null
                activationView?.clearFocus()
                activationMounted.value = false
            }
            compose.waitForIdle()
            activationUploads.forEach { it.close() }
            activationUploads.clear()
            assertTrue("Only this fixture's private JPEGs must be removed", activationFiles.none { it.exists() })
            activationFiles.clear()
        }
    }

    private fun activationUpload(): DirectImageUpload {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Construct only the synthetic owned token. Calling prepare() here would also prune
        // unrelated old upload cache files; that preparation lifecycle has separate tests.
        val id = UUID.randomUUID().toString()
        val file = File(context.cacheDir, "search-upload/activation-$id.jpg")
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        check(file.createNewFile())
        activationFiles += file
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        return try {
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            DirectImageUpload("Google", 1, uri, file, SystemClock.elapsedRealtime(), id).also { activationUploads += it }
        }
        catch (failure: Throwable) { file.delete(); throw failure }
        finally { bitmap.recycle() }
    }

    private fun mountActivationWebView(fixture: ActivationFixture) {
        compose.runOnUiThread { activationMounted.value = true }
        compose.setContent {
            MaterialTheme {
                if (activationMounted.value) AndroidView(factory = { context ->
                    WebView(context).also { view ->
                        activationView = view
                        view.settings.javaScriptEnabled = true
                        view.settings.useWideViewPort = false
                        view.settings.loadWithOverviewMode = false
                        fixture.install(view, production = false)
                        view.loadUrl(ACTIVATION_LOCAL_URL)
                    }
                }, modifier = Modifier.fillMaxSize(), onReset = null, onRelease = { view ->
                    view.removeJavascriptInterface(ACTIVATION_BRIDGE)
                    view.stopLoading(); view.destroy()
                    if (activationView === view) activationView = null
                }) else Text("Activation fixture retired")
            }
        }
    }

    private fun mountActivationSearchBrowser(fixture: ActivationFixture, upload: DirectImageUpload,
                                             approved: MutableState<Boolean> = mutableStateOf(true),
                                             width: MutableState<Dp> = mutableStateOf(360.dp)) {
        compose.runOnUiThread {
            activationOwner = ActivationOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
            activationMounted.value = true
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides activationOwner) {
                MaterialTheme {
                    if (activationMounted.value) Box(Modifier.fillMaxSize()) {
                        SearchBrowser(ACTIVATION_GOOGLE_URL, "Google", true,
                            Modifier.width(width.value).height(480.dp), directUpload = upload,
                            canSubmitDirectUpload = { approved.value && it === upload }, clearChrome = true,
                            onCreated = { view -> activationView = view; fixture.install(view, production = true) },
                            onDisposed = { view ->
                                view.removeJavascriptInterface(ACTIVATION_BRIDGE)
                                if (activationView === view) activationView = null
                            })
                    } else Text("Activation fixture retired")
                }
            }
        }
    }

    private fun activationAwait(condition: () -> Boolean) = compose.waitUntil(10_000, condition)
    private fun activationDrain() {
        val began = SystemClock.elapsedRealtime()
        compose.waitUntil(2_000) { SystemClock.elapsedRealtime() - began >= 700L }
    }
    private fun activationNativeWidth(): Int {
        var width = 0
        compose.runOnUiThread { width = activationView?.width ?: 0 }
        return width
    }
    private fun activationJs(script: String): String {
        val result = AtomicReference<String>()
        val delivered = CountDownLatch(1)
        compose.runOnUiThread {
            requireNotNull(activationView).evaluateJavascript(script) { result.set(it); delivered.countDown() }
        }
        assertTrue("Public WebView JavaScript callback must complete", delivered.await(3, TimeUnit.SECONDS))
        return requireNotNull(result.get())
    }
    private fun activationMetrics(): JSONObject = JSONObject(activationJs("window.fixtureMetrics()")).apply {
        put("nativeWidth", activationNativeWidth())
    }
    private fun activationFrame() {
        val rendered = CountDownLatch(1)
        compose.runOnUiThread {
            requireNotNull(activationView).postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { rendered.countDown() }
            })
        }
        assertTrue("Owned local DOM must reach a visual state", rendered.await(3, TimeUnit.SECONDS))
    }
    private fun activationNativeTouch() {
        activationFrame()
        val rect = JSONObject(activationJs("window.fixtureRect()"))
        val delivered = CountDownLatch(1)
        compose.runOnUiThread {
            val view = requireNotNull(activationView)
            val point = requireNotNull(GoogleDirectUploadPolicy.point(rect.getDouble("x"), rect.getDouble("y"),
                rect.getDouble("vw"), rect.getDouble("vh"), view.width, view.height))
            val downAt = SystemClock.uptimeMillis()
            fun event(action: Int): MotionEvent {
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                val coords = MotionEvent.PointerCoords().apply {
                    x = point.x; y = point.y; size = 1f; pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                }
                return MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(coords),
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            }
            event(MotionEvent.ACTION_DOWN).let { try { assertTrue(view.dispatchTouchEvent(it)) } finally { it.recycle() } }
            val up = Runnable {
                try { event(MotionEvent.ACTION_UP).let { try { view.dispatchTouchEvent(it) } finally { it.recycle() } } }
                finally { activationPendingUp = null; delivered.countDown() }
            }
            activationPendingUp = up
            view.postDelayed(up, 48L)
        }
        assertTrue("Bounded native touch pair must finish", delivered.await(3, TimeUnit.SECONDS))
    }

    private class ActivationOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    data class ActivationClick(val trusted: Boolean, val active: Boolean)
    class ActivationReports {
        val ready = AtomicBoolean()
        val stage = AtomicInteger()
        val clicks = CopyOnWriteArrayList<ActivationClick>()
        val selections = AtomicInteger()
        val selectedCount = AtomicInteger()
        val selectedType = AtomicReference<String>()
        @JavascriptInterface fun ready() { ready.set(true) }
        @JavascriptInterface fun stage(value: Int) { if (value in 0..4) stage.set(value) }
        @JavascriptInterface fun clicked(trusted: Boolean, active: Boolean) {
            if (clicks.size < 8) clicks.add(ActivationClick(trusted, active))
        }
        @JavascriptInterface fun selected(count: Int, type: String) {
            selectedCount.set(count.coerceIn(0, 2)); selectedType.set(if (type == "image/jpeg") type else "other")
            selections.incrementAndGet()
        }
    }

    private class ActivationFixture(val hidden: Boolean) {
        val bridge = ActivationReports()
        val chooserCalls = AtomicInteger()
        val callbackDeliveries = AtomicInteger()
        val deliveredFiles = AtomicInteger()
        val mainRequests = AtomicInteger()
        val commits = AtomicInteger()
        val failures = CopyOnWriteArrayList<String>()

        fun install(view: WebView, production: Boolean) {
            view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            view.addJavascriptInterface(bridge, ACTIVATION_BRIDGE)
            val client = if (production) view.webViewClient else null
            val chrome = if (production) requireNotNull(view.webChromeClient) else null
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse {
                    if (request.isForMainFrame) mainRequests.incrementAndGet()
                    return response(request.url.toString()) // Never null: no real host/subresource fallback.
                }
                @Suppress("DEPRECATION") override fun shouldInterceptRequest(v: WebView, url: String) = response(url)
                override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) { client?.onPageStarted(v, url, favicon) }
                override fun onPageCommitVisible(v: WebView, url: String?) { client?.onPageCommitVisible(v, url); commits.incrementAndGet() }
                override fun onPageFinished(v: WebView, url: String?) { client?.onPageFinished(v, url); commits.incrementAndGet() }
                override fun doUpdateVisitedHistory(v: WebView, url: String?, reload: Boolean) { client?.doUpdateVisitedHistory(v, url, reload) }
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean = true
                override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) failures.add("main-frame-error")
                    client?.onReceivedError(v, request, error)
                }
                override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) {
                    failures.add("unexpected-tls"); handler.cancel()
                }
                override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                    failures.add("renderer-gone"); return client?.onRenderProcessGone(v, detail) ?: true
                }
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(v: WebView, progress: Int) { chrome?.onProgressChanged(v, progress) }
                override fun onShowFileChooser(v: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    chooserCalls.incrementAndGet()
                    val once = AtomicBoolean()
                    val observed = ValueCallback<Array<Uri>> { files ->
                        callbackDeliveries.incrementAndGet()
                        deliveredFiles.set(files?.size ?: 0)
                        if (once.compareAndSet(false, true)) callback.onReceiveValue(files)
                        else failures.add("duplicate-chooser-delivery")
                    }
                    return if (chrome != null) chrome.onShowFileChooser(v, observed, params)
                    else { observed.onReceiveValue(null); true }
                }
            }
        }

        private fun response(url: String): WebResourceResponse {
            val entry = url == ACTIVATION_LOCAL_URL || url == ACTIVATION_GOOGLE_URL
            val text = if (entry) html() else "Synthetic fixture rejects all other requests."
            return WebResourceResponse(if (entry) "text/html" else "text/plain", "UTF-8",
                if (entry) 200 else 404, if (entry) "OK" else "Not Found",
                mapOf("Cache-Control" to "no-store", "Content-Security-Policy" to
                    "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; form-action 'none'; frame-src 'none'"),
                ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        }

        private fun html() = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Owned activation fixture</title><style>
            *{box-sizing:border-box}html,body{margin:0;width:100%;overflow-x:hidden}
            body{font:20px sans-serif;padding:16px}#copy{overflow-wrap:anywhere}
            #upload{display:${if (hidden) "none" else "block"};font:18px sans-serif;max-width:100%;width:100%;height:56px}
            #cover{display:none;position:fixed;inset:0;background:#222;z-index:10}
            </style></head><body><p id="copy">Synthetic local file activation. No form or network upload.</p>
            <div id="control"><input id="upload" type="file" accept="image/jpeg"></div><div id="cover"></div><script>
            const input=document.getElementById('upload'), bridge=window.RippleActivationFixture;
            input.addEventListener('click',e=>bridge.clicked(e.isTrusted,!!navigator.userActivation?.isActive));
            input.addEventListener('change',()=>bridge.selected(input.files.length,input.files[0]?.type||''));
            window.fixtureJsClick=()=>input.click();
            window.fixtureStage=n=>{input.style.display='block';const p=document.getElementById('control');p.setAttribute('aria-disabled',n===3?'true':'false');p.style.opacity=n===4?'0':'1';document.getElementById('cover').style.display=n===1?'block':'none';bridge.stage(n)};
            window.fixtureRect=()=>{const r=input.getBoundingClientRect(),v=visualViewport;
                return {x:r.left+r.width/2-v.offsetLeft,y:r.top+r.height/2-v.offsetTop,vw:v.width,vh:v.height}};
            window.fixtureMetrics=()=>({cssWidth:visualViewport.width,scrollWidth:document.scrollingElement.scrollWidth,
                fontPx:parseFloat(getComputedStyle(document.getElementById('copy')).fontSize)});
            bridge.ready();
            </script></body></html>
        """.trimIndent()
    }

    private companion object {
        const val ACTIVATION_LOCAL_URL = "https://appassets.androidplatform.net/ripple-activation.html"
        const val ACTIVATION_GOOGLE_URL = "https://www.google.com/imghp"
        const val ACTIVATION_BRIDGE = "RippleActivationFixture"
    }

    private fun await(description: String, browser: Synthetic404Browser, condition: () -> Boolean) {
        try { compose.waitUntil(timeoutMillis = 12_000, condition = condition) }
        catch (failure: Throwable) {
            throw AssertionError("$description. Requests=${browser.mainRequests}; HTTP errors=${browser.httpErrors}; " +
                "finished=${browser.finished}; failures=${browser.failures}. Intercepted HTTP status callback " +
                "behavior must be confirmed on this Android WebView version.", failure)
        }
    }

    private fun drainBoundedCallbackWindow() {
        val began = SystemClock.elapsedRealtime()
        // Give queued native WebView work a bounded opportunity to expose an unintended reload.
        // Advancing only the Compose virtual clock would not execute Chromium's network callbacks.
        compose.waitUntil(timeoutMillis = 2_000) { SystemClock.elapsedRealtime() - began >= 600L }
        compose.waitForIdle()
    }

    /** Synthetic URLs/content only. Records evidence without changing state or faking callbacks. */
    private fun diagnostic(label: String, browser: Synthetic404Browser) {
        val report = JSONObject().put("label", label).put("syntheticOnly", true)
            .put("requests", JSONArray(browser.mainRequests)).put("httpErrors", JSONArray(browser.httpErrors))
            .put("finished", JSONArray(browser.finished)).put("failures", JSONArray(browser.failures))
        runCatching {
            compose.waitForIdle()
            compose.runOnUiThread { report.put("current", browser.currentState()) }
            report.put("retryNodes", compose.onAllNodesWithText("Retry", useUnmergedTree = true).fetchSemanticsNodes().size)
            report.put("semantics", compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 12).take(16_000))
        }.onFailure { report.put("snapshotFailure", it.javaClass.simpleName) }
        report.put("events", JSONArray(browser.events.sortedBy { it.getInt("sequence") }))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // Keep a bounded full snapshot plus the same evidence in the instrumentation log.
        runCatching {
            val destination = File(instrumentation.targetContext.filesDir, "validation/browser-retry-$label.json")
            destination.parentFile?.mkdirs()
            destination.writeText(report.toString(2), Charsets.UTF_8)
        }.onFailure { report.put("writeFailure", it.javaClass.simpleName) }
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "BROWSER_RETRY_DIAGNOSTIC $report\n") })
    }

    private class Synthetic404Browser {
        val mainRequests = CopyOnWriteArrayList<String>()
        val httpErrors = CopyOnWriteArrayList<String>()
        val httpStatuses = CopyOnWriteArrayList<Int>()
        val finished = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<JSONObject>()
        private val sequence = AtomicInteger()
        private val began = SystemClock.elapsedRealtime()
        private var webView: WebView? = null
        private var productionClient: WebViewClient? = null

        private fun event(name: String, url: String?, detail: String? = null, includeState: Boolean = true) {
            val number = sequence.incrementAndGet()
            if (number > 160) return
            events.add(JSONObject().put("sequence", number).put("elapsedMillis", SystemClock.elapsedRealtime() - began)
                .put("event", name).put("url", url ?: JSONObject.NULL).put("detail", detail ?: JSONObject.NULL)
                .put("mainThread", Looper.myLooper() == Looper.getMainLooper()).apply {
                    if (includeState && Looper.myLooper() == Looper.getMainLooper()) put("state", currentState())
                })
        }

        fun currentState(): JSONObject {
            check(Looper.myLooper() == Looper.getMainLooper())
            val view = webView
            val state = JSONObject().put("viewUrl", view?.url ?: JSONObject.NULL)
                .put("originalUrl", view?.originalUrl ?: JSONObject.NULL).put("viewProgress", view?.progress ?: -1)
                .put("viewTitle", view?.title ?: JSONObject.NULL).put("windowFocus", view?.hasWindowFocus() == true)
            // Test-only inspection of the state captured by the actual production callback.
            // If compiler representation changes, report unavailable rather than alter it.
            runCatching {
                val client = requireNotNull(productionClient)
                val field = client.javaClass.getDeclaredField("\$state")
                val page = field.apply { isAccessible = true }.get(client)
                listOf("getError", "getImageSearchUnavailable", "getProgress", "getUrl").forEach { getter ->
                    val method = page.javaClass.getDeclaredMethod(getter).apply { isAccessible = true }
                    state.put(getter.removePrefix("get"), method.invoke(page) ?: JSONObject.NULL)
                }
            }.onFailure { state.put("productionStateUnavailable", it.javaClass.simpleName) }
            return state
        }

        fun interceptBeforeLoad(view: WebView) {
            webView = view
            view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            val delegate = view.webViewClient
            productionClient = delegate
            event("created", view.url)
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse {
                    if (request.isForMainFrame) {
                        mainRequests.add(request.url.toString())
                        event("intercept", request.url.toString(), "${request.method}; main frame", includeState = false)
                    }
                    // Preserve production routing/denylist responses; otherwise always return
                    // synthetic data. Returning null here would permit a network request.
                    return delegate.shouldInterceptRequest(v, request) ?: response404()
                }
                @Suppress("DEPRECATION")
                override fun shouldInterceptRequest(v: WebView, url: String): WebResourceResponse =
                    delegate.shouldInterceptRequest(v, url) ?: response404()

                override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                    event("pageStarted-before", url)
                    delegate.onPageStarted(v, url, favicon)
                    event("pageStarted-after", url)
                }
                override fun onPageCommitVisible(v: WebView, url: String?) {
                    event("pageCommitVisible-before", url)
                    delegate.onPageCommitVisible(v, url)
                    event("pageCommitVisible-after", url)
                }
                override fun onPageFinished(v: WebView, url: String?) {
                    event("pageFinished-before", url)
                    delegate.onPageFinished(v, url)
                    finished.add(url.orEmpty())
                    event("pageFinished-after", url)
                }
                override fun doUpdateVisitedHistory(v: WebView, url: String?, isReload: Boolean) {
                    event("history-before", url, "reload=$isReload")
                    delegate.doUpdateVisitedHistory(v, url, isReload)
                    event("history-after", url, "reload=$isReload")
                }
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) =
                    delegate.shouldOverrideUrlLoading(v, request)
                override fun onReceivedHttpError(v: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (request.isForMainFrame) {
                        httpStatuses.add(response.statusCode)
                        httpErrors.add(request.url.toString())
                    }
                    event("httpError-before", request.url.toString(), "status=${response.statusCode}; main=${request.isForMainFrame}")
                    delegate.onReceivedHttpError(v, request, response)
                    event("httpError-after", request.url.toString(), "status=${response.statusCode}; main=${request.isForMainFrame}")
                }
                override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) failures.add("${error.errorCode}:${request.url}")
                    event("error-before", request.url.toString(), "code=${error.errorCode}; main=${request.isForMainFrame}")
                    delegate.onReceivedError(v, request, error)
                    event("error-after", request.url.toString(), "code=${error.errorCode}; main=${request.isForMainFrame}")
                }
                override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) {
                    failures.add("Unexpected SSL callback")
                    delegate.onReceivedSslError(v, handler, error)
                }
                override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                    failures.add("Renderer exited")
                    return delegate.onRenderProcessGone(v, detail)
                }
            }
        }

        private fun response404() = WebResourceResponse("text/html", "UTF-8", 404, "Not Found",
            mapOf("Cache-Control" to "no-store", "Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'"),
            ByteArrayInputStream("<!doctype html><html><head><title>Synthetic404</title></head><body>".plus(
                "Synthetic response. No external document or image was requested.</body></html>").toByteArray(Charsets.UTF_8)))
    }
}
