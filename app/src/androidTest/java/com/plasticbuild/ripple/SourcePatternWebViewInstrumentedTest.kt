package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Actual Chromium DOM, synthetic HTML only, all network loads blocked. */
@RunWith(AndroidJUnit4::class)
class SourcePatternWebViewInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    @Test fun updatedHeaderSelectorsPreserveProtectedContentAndOriginBoundaries() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("sourcePatternWebView") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        val prefix = "source-pattern-fixture-${UUID.randomUUID()}-"
        val folder = File(base.cacheDir, prefix).apply { mkdirs() }
        val preferences = mutableSetOf<String>()
        val app = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir(): File = folder
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val isolated = prefix + name; preferences += isolated
                return base.getSharedPreferences(isolated, Context.MODE_PRIVATE)
            }
        }
        var browser: WebView? = null
        val showBrowser = mutableStateOf(true)
        val finished = AtomicReference<String?>()
        val result = AtomicReference<JSONObject?>()
        val report = JSONArray()
        val storageVerified = JSONObject().put("realAndroidAtomicFile", true)
        val storageReloadVersions = JSONArray()
        storageVerified.put("freshReloadVersions", storageReloadVersions)
        var stage = "storage-version-1"
        var latestObservation: JSONObject? = null
        val protectedIds = listOf("protectedResult", "protectedEditor", "protectedTab", "protectedDialog", "protectedAncestor", "protectedFrame", "protectedForm", "protectedLower", "protectedAvatar", "protectedResultWrapper", "protectedLinkedPicture", "protectedClose", "protectedRoleLink")
        fun manifest(version: Long): ByteArray {
            val rules = JSONArray()
            listOf("google", "bing").forEach { provider ->
                rules.put(JSONObject().put("provider", provider).put("selector", "#fixtureLogo").put("kind", "logo"))
                rules.put(JSONObject().put("provider", provider).put("selector", "#fixtureMenu").put("kind", "menu"))
            }
            rules.put(JSONObject().put("provider", "google").put("selector", "#mutableBrand").put("kind", "logo"))
            protectedIds.forEach { rules.put(JSONObject().put("provider", "google").put("selector", "#$it").put("kind", if (it == "protectedClose") "menu" else "logo")) }
            return JSONObject().put("schema", 1).put("version", version).put("rules", rules).toString().toByteArray()
        }
        try {
            // Fresh store instances exercise Android's real AtomicFile disk reload, with no host shadow.
            val storageFile = File(folder, "isolated-storage-reload.json")
            val storage = SourcePatternStore(storageFile)
            storage.reset()
            storage.install(manifest(1), 100)
            val firstReload = SourcePatternStore(storageFile).read()!!
            assertEquals(1L, firstReload.manifest.version); assertEquals(100L, firstReload.updatedAt)
            storageReloadVersions.put(firstReload.manifest.version)
            stage = "storage-unchanged-version"
            val version1Bytes = storageFile.readBytes()
            storage.install(manifest(1), 150)
            assertArrayEquals(version1Bytes, storageFile.readBytes())
            assertEquals(100L, SourcePatternStore(storageFile).read()!!.updatedAt)
            storageVerified.put("sameVersionPreservedBytes", true).put("sameVersionUpdatedAt", firstReload.updatedAt)
            stage = "storage-version-2"
            storage.install(manifest(2), 200)
            val secondReload = SourcePatternStore(storageFile).read()!!
            assertEquals(2L, secondReload.manifest.version); assertEquals(200L, secondReload.updatedAt)
            assertEquals(SourcePatternSchema.parse(manifest(2)), secondReload.manifest)
            storageReloadVersions.put(secondReload.manifest.version)
            storageVerified.put("upgradeUpdatedAt", secondReload.updatedAt)
            val version2Bytes = storageFile.readBytes()
            fun rejectsAndPreserves(bytes: ByteArray) {
                try { storage.install(bytes, 300); fail("Accepted invalid or stale disk update") }
                catch (_: IllegalArgumentException) { /* Validation must fail before AtomicFile starts writing. */ }
                assertArrayEquals(version2Bytes, storageFile.readBytes())
                assertEquals(secondReload, SourcePatternStore(storageFile).read())
            }
            stage = "storage-invalid-rollback"
            rejectsAndPreserves(String(manifest(3), Charsets.UTF_8).replace("#fixtureLogo", "#search").toByteArray(Charsets.UTF_8))
            storageVerified.put("invalidRollbackPreservedBytes", true)
            stage = "storage-stale-rollback"
            rejectsAndPreserves(manifest(1))
            storageVerified.put("staleRollbackPreservedBytes", true)
            stage = "storage-reset"
            storage.reset()
            assertFalse(storageFile.exists()); assertNull(SourcePatternStore(storageFile).read())
            storageVerified.put("resetClearedDisk", true)
            stage = "webview-create"
            SourcePatternUpdater.reset(app)
            SourcePatternUpdater.configure(app, "https://fixture.example.invalid/patterns.json")
            compose.setContent {
                if (showBrowser.value) AndroidView(modifier = Modifier.fillMaxSize(), factory = { context -> WebView(context).also { view ->
                    browser = view
                    view.settings.javaScriptEnabled = true
                    view.settings.blockNetworkLoads = true
                    view.settings.allowFileAccess = false
                    view.settings.allowContentAccess = false
                    view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    view.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) { finished.set(url) }
                    }
                } }, onReset = null, onRelease = { view ->
                    view.stopLoading(); view.destroy()
                    if (browser === view) browser = null
                })
            }
            compose.waitForIdle()
            fun load(url: String, bing: Boolean = false, challenge: Boolean = false) {
                stage = "load:$url"
                finished.set(null); result.set(null)
                val image = "<svg width='28' height='24'><rect width='20' height='5'/></svg>"
                val hamburger = "<svg viewBox='0 0 24 24' width='24' height='24'><rect x='2' y='2' width='20' height='2'/><rect x='2' y='8' width='20' height='2'/><rect x='2' y='14' width='20' height='2'/></svg>"
                val pixel = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"
                val brand = if (bing) "Bing" else "Google"
                val body = """<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>
                    body{margin:0}header{height:130px;position:relative} .visual{width:32px;height:30px;display:block}
                    #fixtureLogo{position:absolute;left:10px;top:10px}#fixtureMenu{position:absolute;${if (bing) "right" else "left"}:60px;top:10px;width:32px;height:30px}
                    #protectedLower{position:absolute;left:10px;top:250px}dialog{display:block;position:absolute;top:70px;left:200px}
                    #mutableBrand{position:absolute;left:10px;top:50px;width:32px;height:30px}
                    #protectedAvatar,#protectedResultWrapper,#protectedLinkedAnchor,#protectedRoleLink{position:absolute;left:10px;top:90px;width:60px;height:30px}
                    #protectedClose{position:absolute;left:60px;top:90px;width:32px;height:30px}
                    </style></head><body><header>
                    <span class='visual' id='fixtureLogo' aria-label='$brand'>$image</span><button id='fixtureMenu'>$hamburger</button>
                    <img id='mutableBrand' alt='Google logo' src='$pixel'>
                    <article><span class='visual' id='protectedResult'>$image</span></article>
                    <input id='protectedEditor' value='synthetic editable text'>
                    <div role='tablist'><span class='visual' id='protectedTab'>$image</span></div>
                    <dialog><span class='visual' id='protectedDialog'>$image</span></dialog>
                    <div class='visual' id='protectedAncestor'>$image<input value='nested editor'></div>
                    <iframe id='protectedFrame' srcdoc='<p>synthetic frame</p>'></iframe>
                    <form><span class='visual' id='protectedForm'>$image</span></form>
                    <span class='visual' id='protectedLower'>$image</span>
                    <img id='protectedAvatar' alt='Profile photo' src='$pixel'>
                    <span class='visual' id='protectedResultWrapper' aria-label='Google'>$image<a href='https://example.com/result'>Result</a></span>
                    <a id='protectedLinkedAnchor' href='https://www.google.com/search?q=ordinary'><span class='visual' id='protectedLinkedPicture' aria-label='Google'>$image</span></a>
                    <button id='protectedClose'><svg width='24' height='24'><path d='M2 2L22 22M22 2L2 22'/></svg></button>
                    <span class='visual' id='protectedRoleLink' role='link' aria-label='Google'>$image</span>
                    ${if (challenge) "<div class='g-recaptcha'>Synthetic challenge</div>" else ""}
                    </header></body></html>"""
                compose.runOnIdle { browser!!.loadDataWithBaseURL(url, body, "text/html", "UTF-8", url) }
                compose.waitUntil(10_000) { finished.get() == url }
                compose.runOnIdle { browser!!.evaluateJavascript(SearchPageStyle.script(app, url, true), null) }
            }
            fun observe(): JSONObject {
                result.set(null)
                val script = """JSON.stringify((()=>{const names=${JSONArray(listOf("fixtureLogo", "fixtureMenu", "mutableBrand") + protectedIds)};const rows={};for(const name of names){const node=document.getElementById(name),box=node.getBoundingClientRect();rows[name]={display:getComputedStyle(node).display,marked:node.hasAttribute('data-circle-google-brand')||node.hasAttribute('data-circle-google-menu')||node.hasAttribute('data-circle-bing-brand')||node.hasAttribute('data-circle-bing-menu'),sourceOwned:node.hasAttribute('data-circle-source-pattern'),alt:node.getAttribute('alt'),rect:{left:box.left,top:box.top,width:box.width,height:box.height},bundledGoogleImageMatch:node.matches(':is(#gb,#searchform,#search-form,header,[role=banner]) img[alt="Google"]')};}const late={};for(const id of ['lateEditor','lateTab','lateResult']){const node=document.getElementById(id);late[id]=!!node&&getComputedStyle(node).display!=='none'&&getComputedStyle(document.getElementById('fixtureLogo')).display!=='none';}return {rows,late,version:window.__circleSourcePatternVersion||null,editor:document.getElementById('protectedEditor').value,url:location.href};})())"""
                compose.runOnIdle { browser!!.evaluateJavascript(script) { encoded ->
                    val decoded = org.json.JSONTokener(encoded).nextValue() as? String
                    if (decoded != null) result.set(JSONObject(decoded))
                } }
                compose.waitUntil(5_000) { result.get() != null }
                return result.get()!!.also { latestObservation = it }
            }
            fun waitMarkers(expected: Boolean): JSONObject {
                var last = JSONObject()
                compose.waitUntil(10_000) {
                    last = observe()
                    last.getJSONObject("rows").getJSONObject("fixtureLogo").getBoolean("marked") == expected &&
                        last.getJSONObject("rows").getJSONObject("fixtureMenu").getBoolean("marked") == expected
                }
                return last
            }
            val google = "https://www.google.com/search?q=synthetic"
            load(google)
            stage = "bundled-baseline"
            val baseline = observe()
            listOf("fixtureLogo", "fixtureMenu", "mutableBrand").forEach {
                val node = baseline.getJSONObject("rows").getJSONObject(it)
                assertFalse(it, node.getBoolean("marked")); assertNotEquals(it, "none", node.getString("display"))
            }
            stage = "google-updated"
            assertEquals(1L, SourcePatternUpdater.check(app) { manifest(1) }.version)
            // Re-inject into the retained page: unchanged CSS must still notice the new rule version.
            compose.runOnIdle { browser!!.evaluateJavascript(SearchPageStyle.script(app, google, true), null) }
            fun validate(row: JSONObject, hidden: Boolean) {
                val nodes = row.getJSONObject("rows")
                listOf("fixtureLogo", "fixtureMenu").forEach {
                    assertEquals(hidden, nodes.getJSONObject(it).getBoolean("marked"))
                    if (hidden) assertEquals("none", nodes.getJSONObject(it).getString("display"))
                    else assertNotEquals("none", nodes.getJSONObject(it).getString("display"))
                }
                protectedIds.forEach { assertFalse(it, nodes.getJSONObject(it).getBoolean("marked")); assertNotEquals(it, "none", nodes.getJSONObject(it).getString("display")) }
                assertEquals("synthetic editable text", row.getString("editor"))
            }
            var row = waitMarkers(true)
            compose.waitUntil(10_000) {
                row = observe()
                val brand = row.getJSONObject("rows").getJSONObject("mutableBrand")
                brand.getBoolean("marked") && brand.getString("display") == "none"
            }
            validate(row, true); report.put(JSONObject().put("case", "google-updated").put("observed", row))
            assertTrue(row.getJSONObject("rows").getJSONObject("mutableBrand").getBoolean("marked"))
            assertEquals("none", row.getJSONObject("rows").getJSONObject("mutableBrand").getString("display"))
            stage = "google-inserted-editor-tab-result"
            compose.runOnIdle { browser!!.evaluateJavascript("document.getElementById('fixtureLogo').innerHTML+='<input id=lateEditor value=fixture><span role=tab id=lateTab>Tab</span><article id=lateResult>Result</article>'", null) }
            compose.waitUntil(10_000) { row = observe(); !row.getJSONObject("rows").getJSONObject("fixtureLogo").getBoolean("marked") && row.getJSONObject("late").getBoolean("lateEditor") }
            listOf("lateEditor", "lateTab", "lateResult").forEach { assertTrue(it, row.getJSONObject("late").getBoolean(it)) }
            report.put(JSONObject().put("case", "google-inserted-editor-tab-result").put("observed", row))
            compose.runOnIdle { browser!!.evaluateJavascript("for(const id of ['lateEditor','lateTab','lateResult'])document.getElementById(id).remove()", null) }
            waitMarkers(true)
            stage = "google-ancestor-dialog"
            compose.runOnIdle { browser!!.evaluateJavascript("document.querySelector('header').setAttribute('role','dialog')", null) }
            row = waitMarkers(false); validate(row, false); report.put(JSONObject().put("case", "google-ancestor-dialog").put("observed", row))
            compose.runOnIdle { browser!!.evaluateJavascript("document.querySelector('header').removeAttribute('role')", null) }
            waitMarkers(true)
            stage = "google-alt-profile-photo"
            compose.runOnIdle { browser!!.evaluateJavascript("document.getElementById('mutableBrand').setAttribute('alt','Profile photo')", null) }
            compose.waitUntil(10_000) { row = observe(); !row.getJSONObject("rows").getJSONObject("mutableBrand").getBoolean("marked") }
            assertNotEquals("none", row.getJSONObject("rows").getJSONObject("mutableBrand").getString("display"))
            report.put(JSONObject().put("case", "google-alt-profile-photo").put("observed", row))
            load("https://www.bing.com/search?q=synthetic", bing = true)
            row = waitMarkers(true); validate(row, true); report.put(JSONObject().put("case", "bing-updated").put("observed", row))
            load("https://example.com/search?q=synthetic")
            row = observe(); validate(row, false); report.put(JSONObject().put("case", "foreign-origin").put("observed", row))
            load(google, challenge = true)
            row = observe(); validate(row, false); report.put(JSONObject().put("case", "challenge-preserved").put("observed", row))
            load(google)
            waitMarkers(true)
            stage = "bundled-reset"
            SourcePatternUpdater.reset(app)
            compose.runOnIdle { browser!!.evaluateJavascript(SearchPageStyle.script(app, google, true), null) }
            row = waitMarkers(false); validate(row, false); report.put(JSONObject().put("case", "bundled-reset").put("observed", row))
            val reportJson = JSONObject().put("schema", 1).put("syntheticOnly", true).put("networkLoadsBlocked", true)
                .put("userPreferencesChanged", false).put("storage_verified", storageVerified).put("bundled_baseline", baseline).put("cases", report)
            File(base.cacheDir, "ripple126-source-pattern-webview.json").writeText(reportJson.toString(2))
            instrumentation.sendStatus(0, android.os.Bundle().apply { putString("stream", "SOURCE_PATTERN_WEBVIEW ${reportJson}\n") })
        } catch (failure: Throwable) {
            val failureJson = JSONObject().put("schema", 1).put("syntheticOnly", true).put("networkLoadsBlocked", true)
                .put("stage", stage).put("failureClass", failure.javaClass.name).put("failureMessage", failure.message?.take(500))
                .put("storage_verified", storageVerified).put("lastObserved", latestObservation ?: JSONObject.NULL).put("completedCases", report)
            // Bounded last-observation capture uses only this synthetic fixture and does not retry the failing operation.
            try {
                File(base.cacheDir, "ripple126-source-pattern-webview-failure.json").writeText(failureJson.toString(2))
                instrumentation.sendStatus(0, android.os.Bundle().apply { putString("stream", "SOURCE_PATTERN_WEBVIEW_FAILURE ${failureJson}\n") })
            } catch (captureFailure: Throwable) { failure.addSuppressed(captureFailure) }
            throw failure
        } finally {
            try {
                if (browser != null) {
                    compose.runOnIdle { showBrowser.value = false }
                    compose.waitForIdle()
                    assertNull("Compose must release the WebView before ActivityScenario cleanup", browser)
                }
            } finally {
                SourcePatternUpdater.reset(app)
                preferences.forEach { base.deleteSharedPreferences(it) }
                folder.deleteRecursively()
                SourcePatternUpdater.refresh(base)
            }
        }
    }
}
