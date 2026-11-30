package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Opt-in real Binder/JNI fixture. No public test Activity, native call in main, or model download. */
@RunWith(AndroidJUnit4::class)
class RustInferenceWorkerPhysical59InstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val mainPid = Process.myPid()
    private val clients = ArrayList<RustInferenceWorkerClient>()
    private var originalPreferences: Map<String, *>? = null

    @Before fun requireExclusiveOfflineSyntheticPhysicalQa59() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit QA59 physical synthetic worker opt-in is required",
            args.getString("rustWorkerFixture") == "qa59-physical-explicit")
        requireNotNull(args.getString("rustWorkerFixtureId")).also {
            require(it.matches(Regex("b59-[a-z0-9]{8,32}"))) { "Use one root-owned unique fixture ID" }
        }
        assertTrue("This fixture requires an ordinary QA59 debug APK", BuildConfig.DEBUG)
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertTrue("Physical ARM64 only",
            Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertEquals("Worker wire version", 2, RustInferenceWorkerProtocol.VERSION)
        assertNull("Root must disable network before execution; the fixture never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse("Do not interrupt a model transfer", ModelDownloadWork.hasWork())
        originalPreferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
    }

    @After fun closeOnlyOwnedClientsAndCheckMainPreferences(): Unit = runBlocking {
        var failure: Throwable? = null
        for (client in clients.asReversed()) {
            try { client.cancelActive(); client.closeAndJoin() }
            catch (error: Throwable) { if (failure == null) failure = error }
        }
        assertEquals("The app/instrumentation process survived worker retirement", mainPid, Process.myPid())
        originalPreferences?.let { assertEquals("Fixture must not change user preferences", it,
            app.getSharedPreferences("circle_custom", 0).all.toMap()) }
        failure?.let { throw AssertionError("Owned worker retirement was not confirmed; preserve the failed run", it) }
    }

    @Test fun actualPrivateServiceHelloRejectsOldVersionAndAcknowledgesIdleClose() {
        val component = ComponentName(app, RustInferenceWorkerService::class.java)
        @Suppress("DEPRECATION") val service = app.packageManager.getServiceInfo(component, 0)
        assertFalse("Inference service must not be exported", service.exported)
        assertEquals(app.packageName + ":inference", service.processName)
        val firstPid = privateHelloAndClose(component, rejectOldVersion = true)
        val reboundPid = privateHelloAndClose(component, rejectOldVersion = false)
        emit("hello_close_rebind", JSONObject().put("firstWorkerPid", firstPid)
            .put("reboundWorkerPid", reboundPid).put("nativeGeneration", false)
            .put("privateProcess", true).put("oldVersionRejected", true).put("idleClosedAcknowledged", true))
    }

    @Test fun abi2NativeTextStreamsExactlyAndFreshClientRebindsAfterJoinedClose() = runBlocking {
        val request = fixtureRequest()
        val first = newClient()
        val before = streamed(first, request, nextOwner())
        first.closeAndJoin()
        assertFalse(first.reusable())
        val second = newClient()
        val after = streamed(second, request, nextOwner())
        assertEquals("Same synthetic request after joined close/rebind", before.text, after.text)
        assertEquals(before.thinking, after.thinking)
        assertEquals(before.promptTokens, after.promptTokens)
        assertEquals(before.outputTokens, after.outputTokens)
        second.closeAndJoin()
        emit("text_close_rebind", JSONObject().put("abi2GuardTraversed", true)
            .put("answerUtf8Bytes", RustInferenceWorkerProtocol.utf8(after.text).size)
            .put("promptTokens", after.promptTokens).put("outputTokens", after.outputTokens)
            .put("streamExact", true).put("deterministicRebind", true).put("joinedClose", true))
    }

    @Test fun actualStreamingCancellationIsOwnerScopedAndNextClientCanGenerate() = runBlocking {
        val request = fixtureRequest().copy(messages = listOf(RustInferenceWorkerMessage(
            RustInferenceWorkerRole.USER, LONG_SYNTHETIC_PROMPT)), maxOutputTokens = 1024)
        val client = newClient()
        val owner = nextOwner()
        val firstPiece = CompletableDeferred<Unit>()
        val pieceAfterWrongOwner = CompletableDeferred<Unit>()
        val wrongOwnerSent = AtomicBoolean(false)
        val invalidPiece = AtomicBoolean(false)
        val pieces = AtomicInteger()
        val generationJob = SupervisorJob()
        val pending = CoroutineScope(Dispatchers.Default + generationJob).async {
            runCatching { client.generate(request, REQUEST_TIMEOUT_MS, owner) { channel, text ->
                if (channel !in 0..1 || text.isEmpty() || '\uFFFD' in text) invalidPiece.set(true)
                pieces.incrementAndGet(); firstPiece.complete(Unit)
                if (wrongOwnerSent.get()) pieceAfterWrongOwner.complete(Unit)
            } }
        }
        var primaryFailure: Throwable? = null
        try {
            withTimeout(REQUEST_TIMEOUT_MS) { firstPiece.await() }
            val workerPid = awaitPrivateWorkerPid()
            assertFalse("Cancellation fixture must still have actual native work", pending.isCompleted)
            client.cancelRequest(owner + 1)
            wrongOwnerSent.set(true)
            withTimeout(10_000) { pieceAfterWrongOwner.await() }
            assertFalse("Wrong-owner cancellation must not finish this request", pending.isCompleted)
            val began = SystemClock.elapsedRealtime()
            client.cancelRequest(owner)
            val outcome = withTimeout(3_000) { pending.await() }
            val cancellationMs = SystemClock.elapsedRealtime() - began
            assertTrue("Actual cancellation must fail generation", outcome.isFailure)
            assertFalse("Native callback pieces must be valid", invalidPiece.get())
            val failure = outcome.exceptionOrNull()
            assertTrue("Expected cancellation terminal or real child death, not an unrelated native error",
                failure is IllegalStateException && failure.message in setOf(
                    "Inference request ended (${RustInferenceWorkerProtocol.CANCELLED})", "Inference process ended"))
            val reusableAfterRetirement = client.reusable()
            client.closeAndJoin() // Requires native joined acknowledgement or actual child Binder death.
            assertEquals(mainPid, Process.myPid())
            val rebound = newClient()
            val next = streamed(rebound, fixtureRequest(), nextOwner())
            rebound.closeAndJoin()
            emit("owner_cancel_rebind", JSONObject().put("workerPid", workerPid)
                .put("streamPiecesBeforeRetirement", pieces.get()).put("wrongOwnerContinued", true)
                .put("cancelElapsedMs", cancellationMs).put("reusableAfterRetirement", reusableAfterRetirement)
                .put("joinedCloseOrChildDeath", true).put("nextOutputTokens", next.outputTokens))
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                try { client.cancelRequest(owner); withTimeout(5_000) { pending.await() } }
                catch (failure: Throwable) { cleanupFailure = failure }
                finally {
                    generationJob.cancel()
                    try { withTimeout(3_000) { pending.join() } }
                    catch (failure: Throwable) {
                        val previous = cleanupFailure
                        if (previous == null) cleanupFailure = failure else previous.addSuppressed(failure)
                    }
                }
                cleanupFailure?.let { failure ->
                    val original = primaryFailure
                    if (original != null) original.addSuppressed(failure)
                    else throw AssertionError("Owned generation cleanup was not confirmed", failure)
                }
            }
        }
    }

    @Test fun actualNativeDeadlineRetiresOnlyWorkerAndAllowsFreshClient() = runBlocking {
        val client = newClient()
        streamed(client, fixtureRequest(), nextOwner()) // Actual ABI2 model load before deadline case.
        val workerPid = awaitPrivateWorkerPid()
        val request = fixtureRequest().copy(messages = listOf(RustInferenceWorkerMessage(
            RustInferenceWorkerRole.USER, LONG_SYNTHETIC_PROMPT)), maxOutputTokens = 1024)
        // A token ceiling and a counting prompt do not guarantee five seconds of decoding.
        // Load/READY is already complete; test a shorter real deadline without delaying callbacks.
        val deadlineMs = 1_000L
        val pieces = AtomicInteger()
        val firstDeltaMs = AtomicLong(-1)
        val invalidPiece = AtomicBoolean(false)
        val began = SystemClock.elapsedRealtime()
        val result = runCatching {
            withTimeout(4_000) { client.generate(request, deadlineMs, nextOwner()) { channel, text ->
                if (channel !in 0..1 || text.isEmpty() || '\uFFFD' in text) invalidPiece.set(true)
                firstDeltaMs.compareAndSet(-1, SystemClock.elapsedRealtime() - began)
                pieces.incrementAndGet()
            } }
        }
        val elapsed = SystemClock.elapsedRealtime() - began
        assertTrue("The warmed bounded generation must exercise its deadline; normal completion is not timeout proof", result.isFailure)
        val failure = result.exceptionOrNull()
        val workerDied = failure is IllegalStateException && failure.message == "Inference process ended"
        assertTrue("Expected deadline terminal/client timeout or actual child death, not an unrelated native error",
            failure is TimeoutCancellationException || workerDied || (failure is IllegalStateException && failure.message ==
                "Inference request ended (${RustInferenceWorkerProtocol.TIMEOUT})"))
        assertTrue("Actual native streaming must precede this deadline", pieces.get() > 0 && firstDeltaMs.get() in 0 until deadlineMs)
        assertFalse("Native callback pieces must remain valid UTF-8", invalidPiece.get())
        assertTrue("Worker retirement must stay bounded after its 1s deadline; outer 4s timeout is failure",
            elapsed in 900L..3_750L)
        if (workerDied) {
            assertFalse("A watchdog death result must retire that exact private PID",
                app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().any { it.pid == workerPid })
        }
        client.closeAndJoin()
        assertEquals(mainPid, Process.myPid())
        val rebound = newClient()
        val next = streamed(rebound, fixtureRequest(), nextOwner())
        rebound.closeAndJoin()
        emit("deadline_rebind", JSONObject().put("workerPid", workerPid).put("deadlineMs", deadlineMs)
            .put("elapsedMs", elapsed).put("streamPieces", pieces.get()).put("firstDeltaMs", firstDeltaMs.get())
            .put("workerDied", workerDied).put("joinedCloseOrChildDeath", true).put("nextOutputTokens", next.outputTokens))
    }

    private fun newClient() = RustInferenceWorkerClient(app).also(clients::add)

    private suspend fun streamed(client: RustInferenceWorkerClient, request: RustInferenceWorkerRequest,
                                 owner: Long): RustInferenceWorkerResult {
        val answer = StringBuilder(); val thinking = StringBuilder(); var pieces = 0
        val invalidPiece = AtomicBoolean(false)
        val result = withTimeout(REQUEST_TIMEOUT_MS + 3_000) {
            client.generate(request, REQUEST_TIMEOUT_MS, owner) { channel, text ->
                if (channel !in 0..1 || text.isEmpty() || '\uFFFD' in text) invalidPiece.set(true)
                (if (channel == 0) answer else thinking).append(text); pieces++
            }
        }
        assertTrue("Real native streaming is required", pieces > 0)
        assertFalse("Native callback pieces must be valid", invalidPiece.get())
        assertTrue(result.text.isNotBlank()); assertEquals(answer.toString(), result.text)
        assertEquals(thinking.toString(), result.thinking)
        assertTrue(result.promptTokens in 1..4096)
        assertTrue(result.outputTokens in 1..request.maxOutputTokens)
        assertFalse("Successful joined request should retain reusable weights", result.needsReload)
        assertTrue("No unconfirmed retirement may become reusable", client.canStart())
        awaitPrivateWorkerPid()
        return result
    }

    private suspend fun awaitPrivateWorkerPid(): Int = withTimeout(3_000) {
        val manager = app.getSystemService(ActivityManager::class.java)
        var pid: Int? = null
        while (pid == null) {
            pid = manager.runningAppProcesses?.singleOrNull {
                it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
            }?.pid
            if (pid == null) delay(10)
        }
        val found = requireNotNull(pid)
        assertTrue("Child PID must differ from app/instrumentation PID", found > 0 && found != mainPid)
        found
    }

    private suspend fun fixtureRequest(): RustInferenceWorkerRequest = withContext(Dispatchers.IO) {
        val fixtureId = requireNotNull(InstrumentationRegistry.getArguments().getString("rustWorkerFixtureId"))
        require(fixtureId.matches(Regex("b59-[a-z0-9]{8,32}")))
        val directory = File(File(app.noBackupFilesDir.canonicalFile, "rust-inference-worker59-instrumented"), fixtureId)
        assertEquals("Fixture root must not be a symlink", directory.absolutePath, directory.canonicalPath)
        val files = LocalModelCatalog.balanced.files
        val model = File(directory, files[0].name); val projector = File(directory, files[1].name)
        synchronized(verifiedFiles) {
            for ((file, pin) in listOf(model, projector).zip(files)) {
                assertEquals("Fixture model must not be a symlink", file.absolutePath, file.canonicalPath)
                assertEquals(directory.canonicalFile, file.canonicalFile.parentFile)
                assertEquals("Stage exact pinned local fixture before this test", pin.size, file.length())
                val stamp = file.canonicalPath + ":" + file.length() + ":" + file.lastModified()
                if (stamp !in verifiedFiles) {
                    assertEquals("Pinned synthetic model fixture", pin.sha256, sha256(file))
                    verifiedFiles.add(stamp)
                }
            }
        }
        val metadata = File(directory, "metadata")
        assertEquals("Fixture metadata must not be a symlink", metadata.absolutePath, metadata.canonicalPath)
        assertTrue(metadata.isDirectory || metadata.mkdirs())
        val manifest = app.assets.open("rust-inference/manifest.json").use { it.readBytes() }
        assertTrue(manifest.size in 1..32 * 1024)
        assertEquals(MANIFEST_SHA256, sha256(manifest))
        val rows = JSONObject(manifest.toString(Charsets.UTF_8)).getJSONArray("files")
        var count = 0
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            if (row.getString("profile") != "fast") continue
            val name = row.getString("name")
            assertTrue(name in setOf("LICENSE", "config.json", "processor_config.json"))
            assertTrue(row.getInt("bytes") in 1..32 * 1024)
            val bytes = app.assets.open("rust-inference/fast/$name").use { it.readBytes() }
            assertEquals(row.getInt("bytes"), bytes.size); assertEquals(row.getString("sha256"), sha256(bytes))
            val destination = File(metadata, name)
            assertEquals("Do not follow a fixture metadata file symlink", destination.absolutePath, destination.canonicalPath)
            assertEquals(metadata.canonicalFile, destination.canonicalFile.parentFile)
            destination.writeBytes(bytes); count++
        }
        assertEquals(3, count)
        RustInferenceWorkerRequest(RustInferenceWorkerProfile.FAST, model.canonicalPath, projector.canonicalPath,
            metadata.canonicalPath, "You are a concise assistant.",
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Reply with exactly the word READY.")),
            maxOutputTokens = 16, sampler = RustInferenceWorkerSampler(temperature = 0f, seed = 5701),
            backend = RustInferenceWorkerBackend.CPU, cache = RustInferenceWorkerCache.DENSE)
    }

    private fun privateHelloAndClose(component: ComponentName, rejectOldVersion: Boolean): Int {
        check(Looper.myLooper() != Looper.getMainLooper())
        val connected = CountDownLatch(1); val messages = LinkedBlockingQueue<Message>(8)
        val overflow = AtomicBoolean(false)
        var remote: Messenger? = null
        val epoch = nextOwner()
        val reply = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                if (message.sendingUid == Process.myUid() && message.data.getLong("epoch") == epoch) {
                    if (!messages.offer(Message.obtain(message))) overflow.set(true)
                }
            }
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (name == component) remote = Messenger(binder)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
            override fun onNullBinding(name: ComponentName) { connected.countDown() }
        }
        assertTrue(app.bindService(Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE))
        fun send(what: Int, version: Int) = requireNotNull(remote).send(Message.obtain(null, what).apply {
            data = Bundle().apply { putInt("version", version); putLong("epoch", epoch); putLong("request", 0) }
            replyTo = reply
        })
        try {
            assertTrue(connected.await(10, TimeUnit.SECONDS)); assertNotNull(remote)
            if (rejectOldVersion) {
                send(RustInferenceWorkerProtocol.HELLO, 1)
                assertNull("V1 must not acquire a V2 service owner", messages.poll(250, TimeUnit.MILLISECONDS))
            }
            send(RustInferenceWorkerProtocol.HELLO, RustInferenceWorkerProtocol.VERSION)
            val ready = requireNotNull(messages.poll(10, TimeUnit.SECONDS)) { "Real service READY was not received" }
            assertEquals(RustInferenceWorkerProtocol.READY, ready.what)
            assertEquals(RustInferenceWorkerProtocol.VERSION, ready.data.getInt("version"))
            assertEquals(0L, ready.data.getLong("request"))
            val pid = ready.data.getInt("pid")
            assertTrue(pid > 0 && pid != mainPid)
            send(RustInferenceWorkerProtocol.CLOSE, RustInferenceWorkerProtocol.VERSION)
            val closed = requireNotNull(messages.poll(5, TimeUnit.SECONDS)) { "Real service CLOSED was not received" }
            assertEquals(RustInferenceWorkerProtocol.CLOSED, closed.what)
            assertEquals(RustInferenceWorkerProtocol.VERSION, closed.data.getInt("version"))
            assertEquals(0L, closed.data.getLong("request")); assertTrue(closed.data.getBoolean("retired"))
            assertFalse("Unexpected service response flood", overflow.get())
            return pid
        } finally { app.unbindService(connection) }
    }

    private fun emit(case: String, fields: JSONObject) {
        fields.put("case", case).put("mainPid", mainPid).put("syntheticOnly", true)
            .put("backend", "cpu").put("cache", "dense").put("caseBodyPassed", true)
            .put("requiresJUnitAndCleanupPass", true)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple57Worker", fields.toString()) })
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 120_000L
        const val MANIFEST_SHA256 = "887eb0edb6df5c4e347f7af6307529ca2eb7ce260e7bd43019f6496cd4e599bb"
        const val LONG_SYNTHETIC_PROMPT = "Count consecutive integers from 1 towards 100000, separated by spaces. Write only numbers; do not summarize or stop."
        val owners = AtomicLong(570157000)
        val verifiedFiles = HashSet<String>()
        fun nextOwner(): Long = owners.addAndGet(2) // Wrong-owner probe uses the unused adjacent positive token.
    }
}
