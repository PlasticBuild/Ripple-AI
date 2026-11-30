package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LmStudioConnectionTest {
    private class Connection(url: URL, val body: InputStream, private val code: Int = 200) : HttpURLConnection(url) {
        val sent = ByteArrayOutputStream()
        val disconnected = AtomicBoolean(false)
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { disconnected.set(true); body.close() }
        override fun getResponseCode() = code
        override fun getInputStream() = body
        override fun getOutputStream() = sent
    }
    private class WaitingInput : InputStream() {
        val reading = CountDownLatch(1)
        private val stopped = CountDownLatch(1)
        override fun read(): Int { reading.countDown(); check(stopped.await(5, TimeUnit.SECONDS)); throw IOException("Synthetic disconnected socket") }
        override fun close() { stopped.countDown() }
    }
    private class WaitingAfterPrefix(prefix: String) : InputStream() {
        private val prefix = ByteArrayInputStream(prefix.toByteArray(Charsets.UTF_8))
        val waiting = CountDownLatch(1)
        private val stopped = CountDownLatch(1)
        override fun read(): Int = throw AssertionError("A network read must use the bulk method")
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (prefix.available() > 0) return prefix.read(target, offset, length)
            waiting.countDown()
            check(stopped.await(5, TimeUnit.SECONDS))
            throw IOException("Synthetic stopped stream")
        }
        override fun close() { stopped.countDown() }
    }
    private fun server() = ProviderRecord("custom_server", "My server", ProviderKind.LM_STUDIO,
        "exact/model", "https://lan.example.test/v1")

    @Test fun connectionTestUsesOnlyAuthenticatedGetWithoutChatOrPhotoBody(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        lateinit var http: Connection
        val models = ProviderModelCatalog.fetch(app, ProviderKind.LM_STUDIO, "synthetic-private-token",
            "https://lan.example.test", open = { url ->
                Connection(url, ByteArrayInputStream("""{"data":[{"id":"models/vendor/exact"}]}""".toByteArray())).also { http = it }
            })
        assertEquals("https://lan.example.test/v1/models", http.url.toString())
        assertEquals("GET", http.requestMethod)
        assertFalse(http.doOutput); assertEquals(0, http.sent.size())
        assertEquals("Bearer synthetic-private-token", http.getRequestProperty("Authorization"))
        assertFalse(http.instanceFollowRedirects); assertFalse(http.useCaches)
        assertEquals(10_000, http.connectTimeout); assertEquals(10_000, http.readTimeout)
        assertEquals("models/vendor/exact", models.single().id)
        assertTrue(http.disconnected.get())
    }
    @Test fun unauthorizedConnectionTestNeverEchoesCredentialOrServerErrorBody(): Unit = runBlocking {
        val failure = runCatching {
            ProviderModelCatalog.fetch(RuntimeEnvironment.getApplication(), ProviderKind.LM_STUDIO,
                "synthetic-private-token", "https://lan.example.test", open = { url ->
                    Connection(url, ByteArrayInputStream("Private arbitrary server error".toByteArray()), 401)
                })
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(failure!!.message.orEmpty().contains("synthetic-private-token"))
        assertFalse(failure.message.orEmpty().contains("Private arbitrary server error"))
    }
    @Test fun answerStreamsFromTheSameSelectedServerWithoutFunctionDefinitions(): Unit = runBlocking {
        lateinit var http: Connection
        val updates = mutableListOf<String>()
        val answer = OnlineProviderTransport.completeWithConnection(server(), "synthetic-private-token",
            listOf(LumoMessage("user", "Synthetic greeting")), "Synthetic instructions", open = { url ->
                Connection(url, ByteArrayInputStream((
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n").toByteArray())).also { http = it }
            }) { updates.add(it) }
        assertEquals("Hello", answer); assertEquals("Hello", updates.last())
        assertEquals("https://lan.example.test/v1/chat/completions", http.url.toString())
        assertEquals("POST", http.requestMethod)
        assertEquals("Bearer synthetic-private-token", http.getRequestProperty("Authorization"))
        val sent = JSONObject(http.sent.toString("UTF-8"))
        assertEquals("exact/model", sent.getString("model")); assertTrue(sent.getBoolean("stream"))
        assertFalse(sent.has("tools")); assertTrue(http.disconnected.get())
    }
    @Test fun stopDisconnectsTheOwnedAnswerSocketAndDoesNotReportACompletedReply(): Unit = runBlocking {
        val input = WaitingInput()
        lateinit var http: Connection
        var completed = false
        val request = launch(Dispatchers.Default) {
            OnlineProviderTransport.completeWithConnection(server(), "synthetic-private-token",
                listOf(LumoMessage("user", "Synthetic question")), "", open = { url ->
                    Connection(url, input).also { http = it }
                }) { }
            completed = true
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { input.reading.await(5, TimeUnit.SECONDS) })
            withTimeout(5_000) { request.cancelAndJoin() }
            assertTrue(http.disconnected.get()); assertFalse(completed)
            assertTrue(request.isCancelled); assertTrue(request.isCompleted)
        } finally { request.cancel(); input.close(); withTimeout(5_000) { request.join() } }
    }
    @Test fun fragmentedUtf8EventsKeepExactTextModelAndTerminalState(): Unit = runBlocking {
        val text = "Türkçe 🦁 東京"
        val body = ("data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}\r\n\r\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"!\"},\"finish_reason\":\"stop\"}]}\r\n\r\n" +
            "data: [DONE]\r\n\r\n").toByteArray(Charsets.UTF_8)
        for (fragment in listOf(1, 2, 7, 8192)) {
            lateinit var http: Connection
            val updates = mutableListOf<String>()
            val answer = OnlineProviderTransport.completeWithConnection(server(), "synthetic-private-token",
                listOf(LumoMessage("user", "Synthetic question")), "", open = { url ->
                    Connection(url, object : ByteArrayInputStream(body) {
                        override fun read(target: ByteArray, offset: Int, length: Int): Int =
                            super.read(target, offset, minOf(length, fragment))
                    }).also { http = it }
                }) { updates.add(it) }
            assertEquals("$text!", answer)
            assertEquals(answer, updates.last())
            assertTrue(http.disconnected.get())
            assertEquals("exact/model", JSONObject(http.sent.toString("UTF-8")).getString("model"))
        }
    }
    @Test fun stopDuringLaterStreamingDoesNotCompleteOrPublishLateText(): Unit = runBlocking {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
        val input = WaitingAfterPrefix("data: {\"choices\":[{\"delta\":{\"content\":\"Partial reply\"}}]}\n\n")
        lateinit var http: Connection
        val updates = java.util.concurrent.CopyOnWriteArrayList<String>()
        var completed = false
        val request = launch(Dispatchers.Default) {
            OnlineProviderTransport.completeWithConnection(server(), "synthetic-private-token",
                listOf(LumoMessage("user", "Synthetic question")), "", open = { url ->
                    Connection(url, input).also { http = it }
                }) { updates.add(it) }
            completed = true
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { input.waiting.await(5, TimeUnit.SECONDS) })
            assertEquals(listOf("Partial reply"), updates.toList())
            withTimeout(5_000) { request.cancelAndJoin() }
            assertTrue(http.disconnected.get())
            assertFalse(completed)
            assertTrue(request.isCancelled)
            assertEquals(listOf("Partial reply"), updates.toList())
        } finally { request.cancel(); input.close(); withTimeout(5_000) { request.join() } }
    }
    @Test fun stopAlsoDisconnectsAnInFlightContentFreeModelList(): Unit = runBlocking {
        val input = WaitingInput()
        lateinit var http: Connection
        val request = launch(Dispatchers.Default) {
            ProviderModelCatalog.fetch(RuntimeEnvironment.getApplication(), ProviderKind.LM_STUDIO,
                "synthetic-private-token", "https://lan.example.test", open = { url ->
                    Connection(url, input).also { http = it }
                })
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { input.reading.await(5, TimeUnit.SECONDS) })
            withTimeout(5_000) { request.cancelAndJoin() }
            assertTrue(http.disconnected.get()); assertEquals(0, http.sent.size())
            assertTrue(request.isCancelled); assertTrue(request.isCompleted)
        } finally { request.cancel(); input.close(); withTimeout(5_000) { request.join() } }
    }

    @Test fun activeAnswerSocketFailureRemainsAnIoFailure(): Unit = runBlocking {
        lateinit var http: Connection
        val failure = runCatching {
            OnlineProviderTransport.completeWithConnection(server(), "synthetic-private-token",
                listOf(LumoMessage("user", "Synthetic question")), "", open = { url ->
                    Connection(url, object : InputStream() {
                        override fun read(): Int = throw IOException("Synthetic active socket failure")
                    }).also { http = it }
                }) { fail("An unsuccessful socket must not emit an answer") }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("Synthetic active socket failure", failure!!.message)
        assertTrue(http.disconnected.get())
    }
    @Test fun activeModelListSocketFailureRemainsAnIoFailure(): Unit = runBlocking {
        lateinit var http: Connection
        val failure = runCatching {
            ProviderModelCatalog.fetch(RuntimeEnvironment.getApplication(), ProviderKind.LM_STUDIO,
                "synthetic-private-token", "https://lan.example.test", open = { url ->
                    Connection(url, object : InputStream() {
                        override fun read(): Int = throw IOException("Synthetic active socket failure")
                    }).also { http = it }
                })
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("Synthetic active socket failure", failure!!.message)
        assertTrue(http.disconnected.get()); assertEquals(0, http.sent.size())
    }
}
