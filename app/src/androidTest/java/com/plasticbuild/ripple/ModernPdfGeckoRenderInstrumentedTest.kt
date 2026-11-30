package com.plasticbuild.ripple

import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Actual packaged PDF.js viewer in a private Gecko session; only a generated public fixture is inspected. */
@RunWith(AndroidJUnit4::class)
class ModernPdfGeckoRenderInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private var packLease: java.io.Closeable? = null
    @Before fun requireExplicitImportedDocumentPack() {
        assertEquals("Import the matching local document pack explicitly before this real asset test", "true",
            InstrumentationRegistry.getArguments().getString("documentToolPackImported"))
        assertTrue(DocumentToolPack.INSTALL_MESSAGE, DocumentToolPack.installed(app))
        packLease = DocumentToolPack.lease(app)
    }
    @After fun releaseImportedDocumentPack() {
        try { packLease?.close() } finally { packLease = null }
    }

    @Test fun packagedModernViewerRendersSyntheticPdfInOwnedOfflineGecko() {
        assertEquals("Explicit synthetic opt-in is required", "true",
            InstrumentationRegistry.getArguments().getString("geckoPdfSynthetic"))
        assertTrue("Emulator-only fixture", Build.FINGERPRINT.contains("generic") ||
            Build.FINGERPRINT.contains("emulator") || Build.MODEL.contains("sdk", true))
        val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        assertNull("The test UID must have no active network", connectivity.activeNetwork)
        listOf("ip -4 route show table all", "ip -6 route show table all").forEachIndexed { index, command ->
            val routes = instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            }
            assertFalse("External default route must be absent", externalDefaultRoutePresent(routes, ipv6 = index == 1))
        }
        assertNull("The test UID must remain without an active network", connectivity.activeNetwork)

        val generation = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        val returnUrl = "ripplejob${generation.take(32)}://result?nonce=$generation"
        val access = "doc-$generation"
        val pdf = syntheticPdf()
        val requested = ConcurrentHashMap<String, AtomicInteger>()
        val tracked = setOf("offline-pdf/pdfjs-viewer/viewer.html", "offline-pdf/pdfjs-viewer/viewer.mjs",
            "offline-pdf/pdfjs-viewer/pdf.mjs", "offline-pdf/pdfjs-viewer/pdf.worker.mjs", "offline-pdf/qa-fixture.pdf")
        val observer = observerScript(returnUrl).toByteArray(Charsets.UTF_8)
        val viewer = DocumentToolPack.open(app, "offline-pdf/pdfjs-viewer/viewer.html").use { it.readBytes() }
        val html = viewer.toString(Charsets.UTF_8)
        assertEquals(1, Regex("</body>", RegexOption.IGNORE_CASE).findAll(html).count())
        val servedHtml = html.replace("</body>", "<script type=\"module\" src=\"/qa-observer.mjs\"></script></body>")
            .toByteArray(Charsets.UTF_8)
        val selected = mutableStateOf<GeckoSession?>(null)
        var view: GeckoView? = null
        var retired = false
        var hostAlive = true
        var coordinator: InlineDocumentCoordinator? = null
        compose.setContent {
            AndroidView(factory = { context -> GeckoView(context).apply {
                setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                view = this
            } }, modifier = Modifier.fillMaxSize(), update = { current ->
                if (current.session !== selected.value) {
                    current.releaseSession()
                    selected.value?.let(current::setSession)
                }
            }, onRelease = { current ->
                if (!retired) { hostAlive = false; coordinator?.cancel(InlineDocumentCoordinator.Cancellation.OWNER_RETIRED) }
                try { current.releaseSession() } finally { if (view === current) view = null }
            })
        }

        var result: List<Int>? = null
        var engine: GeckoRuntime? = null
        var session: GeckoSession? = null
        var server: OfflinePdfServer? = null
        var gate: GeckoDocumentRequestGate? = null
        var loading = false
        var outcome: InlineDocumentCoordinator.Outcome? = null
        runBlocking {
            withContext(Dispatchers.Main.immediate) {
                val lease = GeckoDocumentRuntime.ownership.acquire()
                    ?: error("Document runtime is occupied or quarantined")
                lateinit var owner: InlineDocumentCoordinator
                val resources = object : InlineDocumentCoordinator.Resources {
                    override fun revokeNetwork() { retired = true; loading = false; gate?.revoke(generation) }
                    override fun closeRenderer() {
                        val owned = session; session = null; selected.value = null
                        try { view?.releaseSession() }
                        finally { if (owned != null) try { owned.setActive(false) } finally { owned.close() } }
                    }
                    override fun closeTransport() { server?.close(); server = null }
                    override fun clearStorage(): CompletableDeferred<Unit> {
                        val complete = CompletableDeferred<Unit>()
                        requireNotNull(engine).storageController.clearData(StorageController.ClearFlags.ALL).accept(
                            { complete.complete(Unit) }, { complete.completeExceptionally(AssertionError("Private Gecko cleanup failed")) })
                        return complete
                    }
                }
                owner = InlineDocumentCoordinator(returnUrl, lease, resources, ownerAvailable = { hostAlive },
                    executionTimeoutMs = 45_000, cleanupTimeoutMs = 10_000)
                coordinator = owner
                outcome = owner.run {
                    engine = GeckoDocumentRuntime.get(app)
                    server = OfflinePdfServer { name ->
                        if (name in tracked) requested.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
                        when (name) {
                            "offline-pdf/qa-fixture.pdf" -> ByteArrayInputStream(pdf)
                            "offline-pdf/qa-observer.mjs" -> ByteArrayInputStream(observer)
                            "offline-pdf/pdfjs-viewer/viewer.html" -> ByteArrayInputStream(servedHtml)
                            else -> DocumentToolPack.open(app, name)
                        }
                    }
                    val activeServer = requireNotNull(server)
                    val entry = "http://${activeServer.authority}/pdfjs-viewer/viewer.html?file=%2Fqa-fixture.pdf"
                    gate = GeckoDocumentRuntime.gate(requireNotNull(engine))
                    val contained = InlineDocumentStartup.start(owner::mayLoad, openOwnedBlank = {
                        val created = GeckoSession(GeckoSessionSettings.Builder().usePrivateMode(true).contextId(generation).build())
                        session = created
                        created.setNavigationDelegate(object : GeckoSession.NavigationDelegate {
                            override fun onLoadRequest(source: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                                if (source !== session || !loading || !owner.mayLoad()) return GeckoResult.fromValue(AllowOrDeny.DENY)
                                if (request.uri.substringBefore('#') == returnUrl) {
                                    // Closed numeric test protocol; never accepts a document string or external URL.
                                    try { result = decodeResult(Uri.parse(request.uri).fragment ?: error("Missing result")) }
                                    catch (_: Exception) { owner.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL); return GeckoResult.fromValue(AllowOrDeny.DENY) }
                                    owner.terminalAcknowledged(InlineDocumentCoordinator.Terminal.SUCCESS)
                                    owner.ownedReturn(returnUrl)
                                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                                }
                                return GeckoResult.fromValue(if (request.uri == entry) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
                            }
                            override fun onSubframeLoadRequest(source: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest) = GeckoResult.fromValue(AllowOrDeny.DENY)
                            override fun onNewSession(source: GeckoSession, uri: String): GeckoResult<GeckoSession> = GeckoResult.fromValue(null)
                            override fun onLoadError(source: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                                if (source === session && !retired) owner.rendererFailed()
                                return null
                            }
                        })
                        created.setPermissionDelegate(object : GeckoSession.PermissionDelegate {
                            override fun onAndroidPermissionsRequest(source: GeckoSession, permissions: Array<out String>?, callback: GeckoSession.PermissionDelegate.Callback) = callback.reject()
                            override fun onContentPermissionRequest(source: GeckoSession, permission: GeckoSession.PermissionDelegate.ContentPermission) = GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                            override fun onMediaPermissionRequest(source: GeckoSession, uri: String, video: Array<out GeckoSession.PermissionDelegate.MediaSource>?, audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?, callback: GeckoSession.PermissionDelegate.MediaCallback) = callback.reject()
                        })
                        created.setPrintDelegate(InlinePdfVisualPrintPolicy)
                        created.setPromptDelegate(object : GeckoSession.PromptDelegate {})
                        created.setContentDelegate(object : GeckoSession.ContentDelegate {
                            override fun onCrash(source: GeckoSession) { if (source === session) owner.rendererFailed() }
                            override fun onKill(source: GeckoSession) { if (source === session) owner.rendererFailed() }
                            override fun onCloseRequest(source: GeckoSession) { if (source === session) owner.rendererClosed() }
                            override fun onExternalResponse(source: GeckoSession, response: WebResponse) {
                                runCatching { response.body?.close() }
                                if (source === session) owner.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
                            }
                        })
                        created.open(requireNotNull(engine)); created.setActive(true); selected.value = created
                    }, arm = { requireNotNull(gate).arm("http://${activeServer.authority}", generation, access, owner) },
                        loadAfterArm = { loading = true; requireNotNull(session).loadUri(entry) })
                    if (!contained) owner.cancel(InlineDocumentCoordinator.Cancellation.PROTOCOL)
                }
            }
        }
        val values = result ?: listOf(1, 0, 0, 0, 0, 0, 0, 0, 0, 3)
        val evidence = JSONObject().put("syntheticOnly", true).put("version", values[0]).put("status", values[1])
            .put("pages", values[2]).put("canvasWidth", values[3]).put("canvasHeight", values[4])
            .put("redPixels", values[5]).put("bluePixels", values[6]).put("darkPixels", values[7])
            .put("defaultsMatch", values[8]).put("errorCode", values[9]).put("resultReceived", result != null)
            .put("privateStorageCleanupAcknowledged", !GeckoDocumentRuntime.ownership.occupied && !GeckoDocumentRuntime.ownership.unavailable)
            .put("physicalCompositorFrameProved", false)
        instrumentation.sendStatus(0, Bundle().apply { putString("geckoPdfResult", evidence.toString()) })
        assertEquals("Rendering and acknowledged storage cleanup must finish", InlineDocumentCoordinator.Outcome.Success, outcome)
        assertFalse(GeckoDocumentRuntime.ownership.occupied); assertFalse(GeckoDocumentRuntime.ownership.unavailable)
        assertEquals(evidence.toString(), 1, values[1]); assertEquals(1, values[2]); assertEquals(1, values[8]); assertEquals(0, values[9])
        val pixels = values[3] * values[4]
        assertTrue(evidence.toString(), pixels > 4_096)
        assertTrue(evidence.toString(), values[5] > pixels / 5 && values[6] > pixels / 5 && values[7] >= 20)
        tracked.forEach { assertTrue("Actual packaged loader/input was not requested: $it", (requested[it]?.get() ?: 0) > 0) }
        assertNull(session); assertNull(server); assertNull(selected.value)
        assertEquals("Synthetic input remains unchanged", syntheticPdf().toList(), pdf.toList())
    }

    // Android's system-only dummy defaults discard traffic. Admit only the two
    // exact observed forms; any gateway, other interface/table or extra field fails.
    private fun externalDefaultRoutePresent(routes: String, ipv6: Boolean): Boolean {
        val expectedDummyDefault = if (ipv6)
            "default dev dummy0 table 1002 proto static metric 1024 pref medium"
        else "default dev dummy0 table 1002 proto static scope link"
        val defaultDestination = Regex("""(?:^|[ \t])(?:default|0\.0\.0\.0/0|::/0)(?:[ \t]|$)""")
        return routes.lineSequence().map(String::trim).any { line ->
            defaultDestination.containsMatchIn(line) && line != expectedDummyDefault
        }
    }

    private fun decodeResult(raw: String): List<Int> {
        require(raw.length <= 128)
        val fields = raw.split(','); require(fields.size == 10)
        require(fields.all { Regex("0|[1-9][0-9]{0,7}").matches(it) })
        val numbers = fields.map(String::toInt)
        require(numbers[0] == 1 && numbers[1] in 0..1 && numbers[2] in 0..1)
        require(numbers[3] in 0..4096 && numbers[4] in 0..4096)
        val pixels = numbers[3] * numbers[4]
        require((5..7).all { numbers[it] <= pixels } && numbers[8] in 0..1 && numbers[9] in 0..5)
        return numbers
    }

    private fun syntheticPdf(): ByteArray {
        val content = "q 1 0 0 rg 0 0 128 256 re f Q\nq 0 0 1 rg 128 0 128 256 re f Q\n" +
            "q 1 1 1 rg 0 100 256 56 re f Q\nBT /F1 14 Tf 0 0 0 rg 25 122 Td (RIPPLE GECKO QA) Tj ET\n"
        val objects = listOf("<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 256 256] /Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>",
            "<< /Length ${content.toByteArray(Charsets.US_ASCII).size} >>\nstream\n${content}endstream",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
        val output = ByteArrayOutputStream()
        fun emit(value: String) { output.write(value.toByteArray(Charsets.US_ASCII)) }
        emit("%PDF-1.4\n"); val offsets = mutableListOf(0)
        objects.forEachIndexed { index, value -> offsets.add(output.size()); emit("${index + 1} 0 obj\n$value\nendobj\n") }
        val xref = output.size(); emit("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.drop(1).forEach { emit(it.toString().padStart(10, '0') + " 00000 n \n") }
        emit("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return output.toByteArray()
    }

    private fun observerScript(returnUrl: String): String = """
        import { PDFViewerApplication as app, PDFViewerApplicationOptions as options } from '/pdfjs-viewer/viewer.mjs';
        let sent = false;
        const report = fields => {
          if (sent) return;
          sent = true;
          location.href = '$returnUrl' + '#' + fields.join(',');
        };
        const fail = code => report([1,0,0,0,0,0,0,0,0,code]);
        const timer = setTimeout(() => fail(3), 30000);
        addEventListener('error', () => fail(1), { once:true });
        addEventListener('unhandledrejection', () => fail(2), { once:true });
        try {
          await app.initializedPromise;
          const api = options.getAll(4);
          const defaults = [['cMapUrl','cmaps'],['standardFontDataUrl','standard_fonts'],['iccUrl','iccs'],['wasmUrl','wasm']]
            .every(([key, dir]) => api[key] === './' + dir + '/' && new URL(api[key], location.href).href === location.origin + '/pdfjs-viewer/' + dir + '/');
          const check = () => {
            if (sent) return;
            const page = app.pdfViewer?.getPageView(0), canvas = page?.canvas;
            if (!app.pdfDocument || page?.renderingState !== 3 || !canvas) return;
            if (app.pdfDocument.numPages !== 1 || canvas.width < 1 || canvas.height < 1 || canvas.width > 4096 || canvas.height > 4096) { fail(4); return; }
            try {
              const pixels = canvas.getContext('2d').getImageData(0,0,canvas.width,canvas.height).data;
              let red=0, blue=0, dark=0;
              for (let i=0; i<pixels.length; i+=4) {
                const r=pixels[i], g=pixels[i+1], b=pixels[i+2], a=pixels[i+3];
                if (a>=240 && r>=200 && g<=30 && b<=30) red++;
                if (a>=240 && b>=200 && r<=30 && g<=30) blue++;
                if (a>=240 && r<=40 && g<=40 && b<=40) dark++;
              }
              clearTimeout(timer);
              report([1,1,app.pdfDocument.numPages,canvas.width,canvas.height,red,blue,dark,defaults?1:0,0]);
            } catch (_) { fail(5); }
          };
          app.eventBus.on('documenterror', () => fail(4));
          app.eventBus.on('pagerendered', check);
          check();
        } catch (_) { fail(5); }
    """.trimIndent()
}
