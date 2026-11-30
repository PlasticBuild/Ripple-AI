package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Actual loopback HTTP bytes; no browser, network service or user document. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantPdfJobServerTest {
    private fun closeableVisualServer(complete: (List<AssistantPdfJobServer.Output>) -> Unit = {},
        ack: (AssistantPdfJobServer.TerminalResponse) -> Unit = {}) : AssistantPdfJobServer {
        val selection = AssistantPdfVisualTools.Selection("compare-pdfs", "Compare PDFs")
        val theme = InlinePdfVisualTheme("#000000", "#000000", "#ffffff", "#aaaaaa", "#123456", "#333333", true)
        return AssistantPdfJobServer(selection.plan().json(),
            listOf(AssistantPdfJobServer.Input("original.pdf", "application/pdf", seed.copyOf()),
                AssistantPdfJobServer.Input("comparison.pdf", "application/pdf", seed.copyOf())),
            { throw IOException() }, {}, complete, {}, afterTerminalResponse = ack,
            visual = InlinePdfVisualPage(selection, theme))
    }

    @Test fun visualNoExportCloseIsExplicitAndAcknowledgesOnlyAfterItsEmptyReceipt() {
        val events = CopyOnWriteArrayList<String>()
        closeableVisualServer(complete = { events += "closed:${it.size}" }, ack = { events += "ack:$it" }).use { owner ->
            assertTrue(JSONObject(String(request(owner, "GET", "plan").body)).getJSONObject("visual").getBoolean("allowCloseWithoutExport"))
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[]}".toByteArray()).status)
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[],\"closedWithoutExport\":\"true\"}".toByteArray()).status)
            assertTrue(events.isEmpty())
            assertEquals(200, request(owner, "POST", "complete", "{\"outputs\":[],\"closedWithoutExport\":true}".toByteArray()).status)
            assertEquals(listOf("closed:0", "ack:SUCCESS"), events.toList())
            assertEquals(410, request(owner, "GET", "plan").status)
        }
    }

    @Test fun automaticEmptyCompletionAndDiscardingStagedVisualFilesCannotClaimSuccess() {
        server().use { owner ->
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[]}".toByteArray()).status)
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[],\"closedWithoutExport\":true}".toByteArray()).status)
        }
        closeableVisualServer().use { owner ->
            val data = byteArrayOf(7, 8, 9)
            val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(200, request(owner, "POST", "outputs/result?name=result.pdf&mime=application%2Fpdf&sha256=$hash",
                data, contentType = "application/octet-stream").status)
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[],\"closedWithoutExport\":true}".toByteArray()).status)
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[\"result\"],\"closedWithoutExport\":true}".toByteArray()).status)
            assertEquals(200, request(owner, "POST", "complete", "{\"outputs\":[\"result\"]}".toByteArray()).status)
        }
    }

    @Test fun noExportTicketRequiresOwnedReturnAndRetiredOrCanceledOwnersCannotPublishIt() {
        val plan = AssistantPdfVisualTools.Selection("compare-pdfs", "Compare PDFs").plan().json()
        val ordinary = AssistantPdfJobs.Ticket("ordinary", plan, emptyList()) {}
        ordinary.pendingOutputs(emptyList())
        assertFalse(ordinary.browserReturned(android.net.Uri.parse(ordinary.returnUrl)))
        fun visual(id: String) = AssistantPdfJobs.Ticket(id, plan, emptyList()) {}.also { it.permitNoExportClose(); it.pendingOutputs(emptyList()) }
        val completed = visual("completed")
        assertFalse(completed.result.isCompleted)
        assertTrue(completed.browserReturned(android.net.Uri.parse(completed.returnUrl)))
        assertTrue(kotlinx.coroutines.runBlocking { completed.result.await() }.isEmpty())
        val cancelled = visual("cancelled")
        cancelled.cancel()
        assertFalse(cancelled.browserReturned(android.net.Uri.parse(cancelled.returnUrl)))
        assertTrue(runCatching { kotlinx.coroutines.runBlocking { cancelled.result.await() } }.exceptionOrNull() is AssistantPdfJobs.Canceled)
        val retired = visual("retired")
        retired.retire()
        assertFalse(retired.browserReturned(android.net.Uri.parse(retired.returnUrl)))
        assertFalse(retired.result.isCompleted)
    }

    @Test fun visualEntryAndViewerReceiveEarlyOwnedBootstrapButPlanStillNeedsAuthentication() {
        val selection = AssistantPdfVisualTools.Selection("form-filler", "PDF Form Filler")
        val page = InlinePdfVisualPage(selection, InlinePdfVisualTheme("#000000", "#000000", "#ffffff", "#aaaaaa", "#123456", "#333333", true))
        val html = "<!DOCTYPE html><html><head><script src=\"/original.js\"></script></head><body>Original</body></html>".toByteArray()
        AssistantPdfJobServer(selection.plan().json(), listOf(AssistantPdfJobServer.Input("original.pdf", "application/pdf", seed.copyOf())),
            { path -> if (path in setOf("offline-pdf/form-filler.html", "offline-pdf/pdfjs-viewer/viewer.html", "offline-pdf/index.html")) html.inputStream() else throw IOException() },
            {}, {}, {}, visual = page).use { owner ->
            assertEquals("/form-filler.html", URI(owner.entryUrl).path)
            assertEquals(403, request(owner, "GET", "plan", auth = false).status)
            val plan = JSONObject(String(request(owner, "GET", "plan").body))
            assertEquals("visual", plan.getString("mode"))
            assertEquals("form-filler", plan.getJSONObject("visual").getString("route"))
            assertEquals(1, plan.getJSONArray("inputs").length())
            val main = String(request(owner, "GET", "/form-filler.html").body)
            assertTrue(main.indexOf("ripple-inline-document-config") < main.indexOf("/original.js"))
            assertTrue(main.contains(URI(owner.entryUrl).rawQuery.substringAfter("job=")))
            assertTrue(String(request(owner, "GET", "/pdfjs-viewer/viewer.html").body).contains("ripple-inline-document-config"))
            assertFalse(String(request(owner, "GET", "/index.html").body).contains("ripple-inline-document-config"))
            val head = request(owner, "HEAD", "/form-filler.html")
            assertEquals(200, head.status); assertEquals(0, head.body.size)
        }
    }

    @Test fun startupFlushMilestonesRequireOwnedSuccessfulGetsAndStopAfterRetirement() {
        val events = CopyOnWriteArrayList<RippleDocStartup.Event>()
        val startup = RippleDocStartup(events::add)
        val css = "body{color:#123456}".toByteArray()
        AssistantPdfJobServer(JSONObject().put("steps", JSONArray()),
            listOf(AssistantPdfJobServer.Input("synthetic.txt", "text/plain", seed.copyOf())),
            { if (it == "offline-pdf/ripple-chat-visual.css") css.inputStream() else throw IOException() },
            {}, {}, {}, onStartup = startup::record).use { owner ->
            assertEquals(403, request(owner, "GET", "plan", auth = false).status)
            assertEquals(403, request(owner, "GET", "inputs/0", origin = "https://foreign.invalid").status)
            assertEquals(404, request(owner, "GET", "inputs/1").status)
            assertEquals(405, request(owner, "HEAD", "plan").status)
            assertEquals(403, request(owner, "GET", "/ripple-chat-visual.css", assetAccess = null).status)
            assertEquals(200, request(owner, "HEAD", "/ripple-chat-visual.css").status)
            assertTrue(events.isEmpty())
            val plan = request(owner, "GET", "plan")
            assertEquals(200, plan.status)
            assertEquals("synthetic.txt", JSONObject(String(plan.body)).getJSONArray("inputs").getJSONObject(0).getString("name"))
            val input = request(owner, "GET", "inputs/0")
            assertEquals(200, input.status); assertArrayEquals(seed, input.body)
            val style = request(owner, "GET", "/ripple-chat-visual.css")
            assertEquals(200, style.status); assertArrayEquals(css, style.body)
            assertEquals(listOf(RippleDocStartup.Event.PLAN_JSON_FLUSHED, RippleDocStartup.Event.INPUT_BYTES_FLUSHED,
                RippleDocStartup.Event.VISUAL_STYLE_FLUSHED), events.toList())
            assertEquals(200, request(owner, "GET", "plan").status)
            assertEquals(3, events.size) // Repeated reads cannot exhaust the fixed per-request trace.
            startup.retire()
            assertArrayEquals(seed, request(owner, "GET", "inputs/0").body)
            assertEquals(RippleDocStartup.Event.RETIRED, events.last())
            assertEquals(4, events.size) // An already retired trace cannot publish a late response milestone.
        }
    }

    @Test fun failedStartupResponseFlushesEmitNothingAndObserverFailuresDoNotAlterResponses() {
        val events = CopyOnWriteArrayList<RippleDocStartup.Event>()
        val css = "body{color:#123456}".toByteArray()
        AssistantPdfJobServer(JSONObject().put("steps", JSONArray()),
            listOf(AssistantPdfJobServer.Input("synthetic.txt", "text/plain", seed.copyOf())),
            { if (it == "offline-pdf/ripple-chat-visual.css") css.inputStream() else throw IOException() },
            {}, {}, {}, onStartup = { events += it; throw IllegalStateException("Synthetic observer failure") }).use { owner ->
            val job = AssistantPdfJobServer::class.java.getDeclaredMethod("job", AssistantPdfJobServer.Request::class.java,
                java.io.InputStream::class.java, OutputStream::class.java, String::class.java).apply { isAccessible = true }
            val asset = AssistantPdfJobServer::class.java.getDeclaredMethod("asset", AssistantPdfJobServer.Request::class.java,
                OutputStream::class.java).apply { isAccessible = true }
            for (route in listOf("plan", "inputs/0", "/ripple-chat-visual.css")) {
                val request = AssistantPdfJobServer.Request("GET", route, mapOf("x-ripple-document" to owner.assetAccess), 0)
                val broken = object : OutputStream() {
                    override fun write(value: Int) {}
                    override fun flush() { throw IOException("Synthetic disconnected renderer") }
                }
                // Exercise the actual HTTP writer, without relying on socket-reset timing.
                try {
                    if (route.startsWith('/')) asset.invoke(owner, request, broken)
                    else job.invoke(owner, request, ByteArrayInputStream(byteArrayOf()), broken, route)
                    fail("Flush must fail")
                } catch (failure: InvocationTargetException) { assertTrue(failure.cause is IOException) }
                assertTrue(events.isEmpty())
            }
            assertEquals(200, request(owner, "GET", "plan").status)
            assertArrayEquals(seed, request(owner, "GET", "inputs/0").body)
            assertArrayEquals(css, request(owner, "GET", "/ripple-chat-visual.css").body)
            assertEquals(listOf(RippleDocStartup.Event.PLAN_JSON_FLUSHED, RippleDocStartup.Event.INPUT_BYTES_FLUSHED,
                RippleDocStartup.Event.VISUAL_STYLE_FLUSHED), events.toList())
        }
    }

    @Test fun onlyExplicitBlankVisualPlansCanHaveNoOriginalInputs() {
        val selection = AssistantPdfVisualTools.Selection("form-creator", "Create PDF Form")
        val theme = InlinePdfVisualTheme("#000000", "#000000", "#ffffff", "#aaaaaa", "#123456", "#333333", true)
        AssistantPdfJobServer(selection.plan().json(), emptyList(), { throw IOException() }, {}, {}, {},
            visual = InlinePdfVisualPage(selection, theme)).use { owner ->
            assertEquals(0, JSONObject(String(request(owner, "GET", "plan").body)).getJSONArray("inputs").length())
            assertEquals(404, request(owner, "GET", "inputs/0").status)
        }
        try { AssistantPdfJobServer(AssistantPdfPlan(listOf(AssistantPdfPlan.Step("compress-pdf", JSONObject()))).json(),
            emptyList(), { throw IOException() }, {}, {}, {}); fail("accepted empty automatic input") }
        catch (_: IllegalArgumentException) { }
        try { AssistantPdfJobServer(AssistantPdfPlan(listOf(AssistantPdfPlan.Step("compress-pdf", JSONObject()))).json(),
            emptyList(), { throw IOException() }, {}, {}, {}, visual = InlinePdfVisualPage(selection, theme))
            fail("accepted mismatched visual route") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun visualEngineFailuresNeverAcquireOnlineFallbackEligibilityAndReturnNeedsVerifiedOutput() {
        val selection = AssistantPdfVisualTools.Selection("edit-pdf", "Edit PDF")
        val ticket = AssistantPdfJobs.Ticket("synthetic-owner", selection.plan().json(), emptyList()) {}
        ticket.fail(AssistantPdfJobServer.FailureReason.ENGINE_FAILURE)
        assertFalse(ticket.browserReturned(android.net.Uri.parse(ticket.returnUrl)))
        val failure = runCatching { kotlinx.coroutines.runBlocking { ticket.result.await() } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(failure is AssistantPdfJobs.LocalConversionUnavailable)
        val cancelled = AssistantPdfJobs.Ticket("synthetic-owner-2", selection.plan().json(), emptyList()) {}
        cancelled.fail(AssistantPdfJobServer.FailureReason.USER_CANCELLED)
        cancelled.fail(AssistantPdfJobServer.FailureReason.ENGINE_FAILURE)
        cancelled.browserReturned(android.net.Uri.parse(cancelled.returnUrl))
        assertTrue(runCatching { kotlinx.coroutines.runBlocking { cancelled.result.await() } }.exceptionOrNull() is AssistantPdfJobs.Canceled)
    }

    private val seed = byteArrayOf(1, 2, 3, 4)
    private fun server(complete: (List<AssistantPdfJobServer.Output>) -> Unit = {}, fail: (AssistantPdfJobServer.FailureReason) -> Unit = {},
        ack: (AssistantPdfJobServer.TerminalResponse) -> Unit = {}) =
        AssistantPdfJobServer(JSONObject().put("steps", JSONArray()),
            listOf(AssistantPdfJobServer.Input("synthetic.txt", "text/plain", seed.copyOf())),
            { if (it == "offline-pdf/index.html") ByteArrayInputStream("<html>synthetic</html>".toByteArray()) else throw IOException() }, {}, complete, fail,
            afterTerminalResponse = ack)
    private data class Response(val status: Int, val headers: String, val body: ByteArray)
    private fun request(owner: AssistantPdfJobServer, method: String, route: String, data: ByteArray = byteArrayOf(),
                        auth: Boolean = true, origin: String? = "http://${owner.authority}", contentType: String = "application/json",
                        tokenOverride: String? = null, assetAccess: String? = owner.assetAccess, extraHeaders: String = ""): Response {
        val token = tokenOverride ?: URI(owner.entryUrl).rawQuery.substringAfter("job=")
        val path = if (route.startsWith('/')) route else "/_ripple/job/$token/$route"
        return Socket("127.0.0.1", owner.authority.substringAfter(':').toInt()).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().apply {
                write(buildString {
                    append("$method $path HTTP/1.1\r\nHost: ${owner.authority}\r\n")
                    if (auth) append("X-Ripple-Job: $token\r\n")
                    if (assetAccess != null) append("X-Ripple-Document: $assetAccess\r\n")
                    append(extraHeaders)
                    if (origin != null) append("Origin: $origin\r\n")
                    append("Content-Type: $contentType\r\nContent-Length: ${data.size}\r\n\r\n")
                }.toByteArray()); write(data); flush()
            }
            val raw = socket.getInputStream().readBytes()
            val boundary = raw.indices.first { index -> index + 3 < raw.size && raw[index] == 13.toByte() && raw[index + 1] == 10.toByte() && raw[index + 2] == 13.toByte() && raw[index + 3] == 10.toByte() }
            val headers = String(raw, 0, boundary, Charsets.US_ASCII)
            Response(headers.substringBefore('\r').split(' ')[1].toInt(), headers, raw.copyOfRange(boundary + 4, raw.size))
        }
    }
    @Test fun staticAssetsRejectMissingForgedAndDuplicateCredentialsBeforeOpeningTheAsset() {
        var opened = 0
        AssistantPdfJobServer(JSONObject().put("steps", JSONArray()),
            listOf(AssistantPdfJobServer.Input("synthetic.txt", "text/plain", seed.copyOf())),
            { opened++; ByteArrayInputStream("<html>private bootstrap</html>".toByteArray()) }, {}, {}, {}).use { owner ->
            val jobToken = URI(owner.entryUrl).rawQuery.substringAfter("job=")
            for (credential in listOf(null, "", "doc-" + "0".repeat(64), jobToken)) {
                for (method in listOf("GET", "HEAD")) {
                    val denied = request(owner, method, "/index.html", assetAccess = credential)
                    assertEquals(403, denied.status); assertEquals(0, denied.body.size)
                }
            }
            assertEquals(0, opened)
            assertEquals(400, request(owner, "GET", "/index.html",
                extraHeaders = "x-RIPPLE-document: ${owner.assetAccess}\r\n").status)
            assertEquals(0, opened)
            val allowed = request(owner, "GET", "/index.html", auth = false)
            assertEquals(200, allowed.status); assertTrue(String(allowed.body).contains("private bootstrap"))
            assertFalse(String(allowed.body).contains(owner.assetAccess))
            assertEquals(200, request(owner, "HEAD", "/index.html", auth = false).status)
            assertEquals(2, opened)
            assertEquals(403, request(owner, "GET", "plan", auth = false).status)
        }
    }

    @Test fun assetCredentialsArePerOwnerAndRevocationDoesNotGrantJobAuthorityOrRetireASuccessor() {
        server().use { first -> server().use { second ->
            assertNotEquals(first.assetAccess, second.assetAccess)
            assertEquals(403, request(second, "GET", "/index.html", assetAccess = first.assetAccess).status)
            assertEquals(403, request(second, "GET", "plan", tokenOverride = second.assetAccess).status)
            first.revokeAssetAccess()
            assertEquals(403, request(first, "GET", "/index.html").status)
            assertEquals(200, request(second, "GET", "/index.html").status)
            // Asset revocation is independent of the existing authenticated job cleanup protocol.
            assertEquals(200, request(first, "GET", "plan").status)
        } }
    }

    @Test fun revocationDuringHtmlPreparationCannotPublishTheLateCredentialBearingBootstrap() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val selection = AssistantPdfVisualTools.Selection("form-filler", "PDF Form Filler")
        val theme = InlinePdfVisualTheme("#000000", "#000000", "#ffffff", "#aaaaaa", "#123456", "#333333", true)
        val html = "<!doctype html><html><head></head><body>synthetic</body></html>".toByteArray()
        try { AssistantPdfJobServer(selection.plan().json(),
            listOf(AssistantPdfJobServer.Input("synthetic.pdf", "application/pdf", seed.copyOf())),
            { object : ByteArrayInputStream(html) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
                    return super.read(bytes, offset, length)
                }
            } }, {}, {}, {}, visual = InlinePdfVisualPage(selection, theme)).use { owner ->
            val response = executor.submit<Response> { request(owner, "GET", "/form-filler.html") }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            owner.revokeAssetAccess(); release.countDown()
            val denied = response.get(3, TimeUnit.SECONDS)
            assertEquals(403, denied.status); assertEquals(0, denied.body.size)
        } } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun SessionPlanAndInputNeedExactTokenAndOrigin() = server().use { owner ->
        assertEquals(403, request(owner, "GET", "plan", auth = false).status)
        assertEquals(403, request(owner, "GET", "plan", tokenOverride = "a".repeat(64)).status)
        assertEquals(403, request(owner, "GET", "plan", origin = "https://foreign.invalid").status)
        val response = request(owner, "GET", "plan")
        assertEquals(200, response.status)
        assertEquals("synthetic.txt", JSONObject(String(response.body)).getJSONArray("inputs").getJSONObject(0).getString("name"))
        assertArrayEquals(seed, request(owner, "GET", "inputs/0").body)
        assertEquals(404, request(owner, "GET", "inputs/1").status)
        assertTrue(response.headers.contains("Cache-Control: no-store"))
        assertFalse(response.headers.contains("Access-Control-Allow-Origin"))
    }
    @Test fun UploadMustMatchHashAndCompleteMustSelectEveryOutputExactlyOnce() {
        val results = CopyOnWriteArrayList<List<AssistantPdfJobServer.Output>>()
        server(complete = results::add).use { owner ->
            val data = "synthetic output".toByteArray()
            val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
            val route = "outputs/one?name=result.txt&mime=text%2Fplain&sha256=$sha"
            assertEquals(403, request(owner, "POST", route, data, origin = null, contentType = "application/octet-stream").status)
            assertEquals(400, request(owner, "POST", route.replace(sha, "0".repeat(64)), data, contentType = "application/octet-stream").status)
            assertEquals(200, request(owner, "POST", route, data, contentType = "application/octet-stream").status)
            assertEquals(409, request(owner, "POST", route, data, contentType = "application/octet-stream").status)
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[\"other\"]}".toByteArray()).status)
            assertEquals(400, request(owner, "POST", "complete", "{\"outputs\":[\"one\",\"one\"]}".toByteArray()).status)
            assertTrue(results.isEmpty())
            assertEquals(200, request(owner, "POST", "complete", "{\"outputs\":[\"one\"]}".toByteArray()).status)
            assertEquals(1, results.size); assertArrayEquals(data, results.single().single().bytes)
            assertEquals(410, request(owner, "GET", "plan").status)
        }
    }
    @Test fun AuthorizedAssetsHaveIsolationHeadersButCannotExposeJobInputs() = server().use { owner ->
        val response = request(owner, "GET", "/index.html", auth = false)
        assertEquals(200, response.status)
        assertTrue(response.headers.contains("Cross-Origin-Opener-Policy: same-origin"))
        assertTrue(response.headers.contains("Cross-Origin-Embedder-Policy: require-corp"))
        assertEquals(404, request(owner, "GET", "/inputs/0", auth = false).status)
        assertEquals(400, request(owner, "GET", "/../private", auth = false).status)
    }
    @Test fun VerifiedOutputsAreStagedBeforeTheSuccessfulTerminalResponseIsAcknowledged() {
        val events = CopyOnWriteArrayList<String>()
        server(complete = { events += "staged" }, ack = { events += "ack:$it" }).use { owner ->
            val data = "synthetic output".toByteArray()
            val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(200, request(owner, "POST", "outputs/one?name=result.txt&mime=text%2Fplain&sha256=$sha", data,
                contentType = "application/octet-stream").status)
            assertTrue(events.isEmpty())
            assertEquals(200, request(owner, "POST", "complete", "{\"outputs\":[\"one\"]}".toByteArray()).status)
            assertEquals(listOf("staged", "ack:SUCCESS"), events.toList())
        }
    }
    @Test fun FailedTerminalFlushCannotAcknowledgeCancellationOrEngineFailure() {
        for (cancelled in listOf(true, false)) {
            val staged = CopyOnWriteArrayList<AssistantPdfJobServer.FailureReason>()
            val acknowledgments = CopyOnWriteArrayList<AssistantPdfJobServer.TerminalResponse>()
            server(fail = staged::add, ack = acknowledgments::add).use { owner ->
                val body = "{\"cancelled\":$cancelled}".toByteArray()
                val request = AssistantPdfJobServer.Request("POST", "/synthetic", mapOf("content-type" to "application/json"), body.size)
                val broken = object : OutputStream() {
                    override fun write(value: Int) {}
                    override fun flush() { throw IOException("Synthetic disconnected renderer") }
                }
                // Fault injection at the real response stream; no socket-reset timing assumption.
                val route = AssistantPdfJobServer::class.java.getDeclaredMethod("job", AssistantPdfJobServer.Request::class.java,
                    java.io.InputStream::class.java, OutputStream::class.java, String::class.java).apply { isAccessible = true }
                try { route.invoke(owner, request, ByteArrayInputStream(body), broken, "fail"); fail("Flush must fail") }
                catch (failure: InvocationTargetException) { assertTrue(failure.cause is IOException) }
                assertEquals(listOf(if (cancelled) AssistantPdfJobServer.FailureReason.USER_CANCELLED else
                    AssistantPdfJobServer.FailureReason.ENGINE_FAILURE), staged.toList())
                assertTrue(acknowledgments.isEmpty())
            }
        }
    }
    @Test fun FailureIsTerminalAndNeverEchoesDocumentData() {
        val failures = CopyOnWriteArrayList<AssistantPdfJobServer.FailureReason>()
        server(fail = failures::add).use { owner ->
            val response = request(owner, "POST", "fail", "{\"message\":\"cancelled PRIVATE SECRET\",\"cancelled\":false}".toByteArray())
            assertEquals(200, response.status)
            assertEquals(listOf(AssistantPdfJobServer.FailureReason.ENGINE_FAILURE), failures.toList())
            assertFalse(String(response.body).contains("PRIVATE SECRET"))
            assertEquals(410, request(owner, "GET", "inputs/0").status)
        }
    }
    @Test fun FailureRequiresAnActualBooleanBeforeMakingTheJobTerminal() {
        val failures = CopyOnWriteArrayList<AssistantPdfJobServer.FailureReason>()
        server(fail = failures::add).use { owner ->
            listOf("{}", "{\"cancelled\":null}", "{\"cancelled\":\"true\"}", "{\"cancelled\":0}", "{\"cancelled\":{}}")
                .forEach { payload ->
                    assertEquals(400, request(owner, "POST", "fail", payload.toByteArray()).status)
                    assertEquals(200, request(owner, "GET", "plan").status)
                    assertTrue(failures.isEmpty())
                }
            val response = request(owner, "POST", "fail", "{\"message\":\"PRIVATE SECRET\",\"cancelled\":true}".toByteArray())
            assertEquals(200, response.status)
            assertEquals(listOf(AssistantPdfJobServer.FailureReason.USER_CANCELLED), failures.toList())
            assertFalse(String(response.body).contains("PRIVATE SECRET"))
            assertEquals(410, request(owner, "POST", "complete", "{\"outputs\":[]}".toByteArray()).status)
        }
    }
    @Test fun ClosingOwnerErasesItsCopiesAndRefusesFurtherConnections() {
        val bytes = seed.copyOf()
        val owner = AssistantPdfJobServer(JSONObject(), listOf(AssistantPdfJobServer.Input("synthetic", "text/plain", bytes)), { throw IOException() }, {}, {}, {})
        val port = owner.authority.substringAfter(':').toInt()
        owner.close(); owner.close()
        assertArrayEquals(ByteArray(seed.size), bytes)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), seed)
        try { Socket("127.0.0.1", port).close(); fail("Closed job accepted a connection") } catch (_: IOException) { }
    }
    @Test fun ParserRejectsAmbiguousBodiesWrongHostsAndTraversal() {
        listOf(
            "GET / HTTP/1.1\r\nHost: other\r\n\r\n",
            "GET / HTTP/1.1\r\nHost: 127.0.0.1:1\r\nContent-Length: 1\r\n\r\nx",
            "POST / HTTP/1.1\r\nHost: 127.0.0.1:1\r\nTransfer-Encoding: chunked\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: 127.0.0.1:1\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n",
            "GET /%2e%2e/private HTTP/1.1\r\nHost: 127.0.0.1:1\r\n\r\n",
        ).forEach { value ->
            try { AssistantPdfJobServer.Request.read(ByteArrayInputStream(value.toByteArray()), "127.0.0.1:1"); fail(value) }
            catch (_: IllegalArgumentException) { }
        }
    }
}
