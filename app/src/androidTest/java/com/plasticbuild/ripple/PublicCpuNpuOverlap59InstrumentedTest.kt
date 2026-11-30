package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

/** Fixed-public, explicit QA experiment. This is not an Automatic/Fusion production trigger. */
@RunWith(AndroidJUnit4::class)
class PublicCpuNpuOverlap59InstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val mainPid = Process.myPid()
    private val cpuClients = ArrayList<Tasker>()
    private val npuClients = ArrayList<RustInferenceWorkerClient>()
    private var preferences: Map<String, *>? = null
    private lateinit var fixture: String
    private lateinit var epoch: String
    private var taskerUid = -1

    @Before fun requireExplicitOfflineIsolatedPublicExperiment() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Root must explicitly authorize this two-process public experiment",
            args.getString("publicOverlapFixture") == "qa59-public-overlap-explicit" &&
                args.getString("otherLocalModelsRetired") == "root-verified-live-processes")
        fixture = requireNotNull(args.getString("overlapFixtureId"))
        epoch = requireNotNull(args.getString("overlapPairEpoch"))
        val taskerSha = requireNotNull(args.getString("taskerApkSha256"))
        require(fixture.matches(Regex("b59-overlap-[a-z0-9]{8,24}")) && epoch.matches(Regex("[a-f0-9]{32}")) &&
            taskerSha.matches(Regex("[a-f0-9]{64}")))
        assertTrue(BuildConfig.DEBUG); assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals(app.packageName + ".test", instrumentation.context.packageName)
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertTrue(Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertTrue(GenieXRuntimePack.supportedDevice())
        assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork()); assertNull(privatePid())
        assertNull("This question must actually exercise the classifier", LocalTaskRouter.deterministic(QUESTION))
        @Suppress("DEPRECATION") val info = app.packageManager.getPackageInfo(TASKER, PackageManager.GET_SIGNING_CERTIFICATES)
        val installed = requireNotNull(info.applicationInfo)
        taskerUid = installed.uid
        assertTrue(taskerUid > 0 && taskerUid != Process.myUid())
        assertEquals(135L, info.longVersionCode); assertEquals("Build59-tasker", info.versionName)
        assertTrue(installed.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val signatures = requireNotNull(info.signingInfo)
        assertFalse(signatures.hasMultipleSigners()); assertEquals(1, signatures.apkContentsSigners.size)
        assertEquals(TASKER_CERT, sha(signatures.apkContentsSigners.single().toByteArray()))
        val apk = File(installed.sourceDir)
        assertTrue(apk.isFile && apk.length() in 1..64 * 1024 * 1024L)
        assertEquals(taskerSha, apk.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(1024 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            hex(digest.digest())
        })
        @Suppress("DEPRECATION") val service = app.packageManager.getServiceInfo(ComponentName(TASKER, SERVICE), 0)
        assertTrue(service.exported); assertEquals(TASKER + ":tasker", service.processName)
        assertEquals(taskerUid, service.applicationInfo.uid)
        val directory = File(app.noBackupFilesDir.canonicalFile, "rust-inference-overlap59-instrumented/$fixture")
        assertTrue(directory.isDirectory); assertEquals(directory.absolutePath, directory.canonicalPath)
        assertEquals(setOf("fixture.json"), requireNotNull(directory.list()).toSet())
        val marker = File(directory, "fixture.json")
        assertTrue(marker.isFile && marker.length() in 1..512); assertEquals(marker.absolutePath, marker.canonicalPath)
        val raw = marker.readBytes(); assertTrue(raw.all { it.toInt() in 0..127 })
        val json = JSONObject(raw.toString(Charsets.US_ASCII))
        assertEquals(setOf("schema", "fixtureId", "pairEpoch", "taskerApkSha256", "modelSha256", "runtimeManifestSha256"), json.keys().asSequence().toSet())
        assertEquals(1, json.getInt("schema")); assertEquals(fixture, json.getString("fixtureId"))
        assertEquals(epoch, json.getString("pairEpoch")); assertEquals(taskerSha, json.getString("taskerApkSha256"))
        assertEquals(RustInferenceNpuPolicy.SHA, json.getString("modelSha256"))
        assertEquals(GenieXRuntimePack.MANIFEST_SHA, json.getString("runtimeManifestSha256"))
        assertTrue(GenieXRuntimePack.installed(app))
        preferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
    }

    @After fun retireBothOwnedProcessesAndKeepPreferences(): Unit = runBlocking {
        var error: Throwable? = null
        suspend fun retain(block: suspend () -> Unit) { try { block() } catch (failure: Throwable) {
            if (error == null) error = failure else error!!.addSuppressed(failure)
        } }
        for (cpu in cpuClients.asReversed()) retain { cpu.closeAndProveDeath(cancel = true) }
        for (npu in npuClients.asReversed()) retain { npu.cancelActive(); npu.closeAndJoin() }
        retain { assertNull(privatePid()); assertEquals(mainPid, Process.myPid())
            preferences?.let { assertEquals(it, app.getSharedPreferences("circle_custom", 0).all.toMap()) } }
        error?.let { throw AssertionError("Both owned process retirements must be confirmed; keep failed evidence", it) }
    }

    @Test fun sequentialThenActualClassifierPrepareOverlapWithCpuDeathBeforeAnswer(): Unit = runBlocking {
        withTimeout(280_000) {
            val sequential = cohort("sequential")
            assertNull("No previous NPU owner may cross the cohort boundary", privatePid())
            val overlap = cohort("overlap")
            emit("comparison", JSONObject().put("sequentialCompoundMs", sequential).put("overlapCompoundMs", overlap)
                .put("orderedSingleABSample", true).put("speedupEstablished", false)
                .put("normalOneModelPolicyChanged", false))
        }
    }

    private suspend fun cohort(label: String): Long = coroutineScope {
        val cpu = Tasker(label).also(cpuClients::add)
        val npu = RustInferenceWorkerClient(app).also(npuClients::add)
        var pending: kotlinx.coroutines.Deferred<Result<Unit>>? = null
        var primary: Throwable? = null
        val began = now()
        val memory = ActivityManager.MemoryInfo().also(app.getSystemService(ActivityManager::class.java)::getMemoryInfo)
        val thermal = app.getSystemService(android.os.PowerManager::class.java).currentThermalStatus
        assertFalse("Resource pressure refuses the experiment; no invented combined-RAM safety estimate", memory.lowMemory)
        assertTrue("Do not run this experiment under severe heat", thermal < android.os.PowerManager.THERMAL_STATUS_SEVERE)
        emit(label + "_admission", JSONObject().put("availableMemoryBytes", memory.availMem)
            .put("totalMemoryBytes", memory.totalMem).put("lowMemory", memory.lowMemory).put("thermalStatus", thermal)
            .put("combinedResidentMemorySafetyProven", false))
        val prepareStart = AtomicLong(); val prepareEnd = AtomicLong()
        var npuPid = -1; var npuPidAt = 0L
        val memorySamples = MemorySamples()
        var memoryJob: kotlinx.coroutines.Job? = null
        try {
            memoryJob = launch(Dispatchers.IO) { while (isActive) { memorySamples.sample(); delay(250) } }
            cpu.bind(); cpu.start()
            if (label == "overlap") {
                withTimeout(15_000) { cpu.classifyStarted.await() }
                pending = async { runCatching { prepareStart.set(now()); npu.prepare(model(), PREPARE_MS, nextOwner()); prepareEnd.set(now()) } }
                npuPid = awaitPrivatePid(); npuPidAt = now()
            }
            val classified = withTimeout(15_000) { cpu.result.await() }
            val decision = requireNotNull(LocalTaskRouter.decode(requireNotNull(classified.getString("rawHint"))))
            assertEquals(AutomaticTaskTier.COMPLEX, decision.tier); assertEquals(AutomaticAppContext.NONE, decision.context)
            assertTrue(classified.getBoolean("joinedRelease"))
            val cpuDeath = cpu.closeAndProveDeath(cancel = false)
            if (label == "sequential") {
                prepareStart.set(now()); npu.prepare(model(), PREPARE_MS, nextOwner()); prepareEnd.set(now())
                npuPid = awaitPrivatePid(); npuPidAt = now()
            } else withTimeout(PREPARE_MS + 3_000) { requireNotNull(pending).await().getOrThrow() }
            assertTrue(npu.canStart()); assertEquals(npuPid, privatePid())
            val beforeAnswer = ActivityManager.MemoryInfo().also(app.getSystemService(ActivityManager::class.java)::getMemoryInfo)
            assertFalse("Memory pressure forbids answer dispatch", beforeAnswer.lowMemory)
            assertTrue(app.getSystemService(android.os.PowerManager::class.java).currentThermalStatus < android.os.PowerManager.THERMAL_STATUS_SEVERE)
            val cpuStart = classified.getLong("classifyStartNs"); val cpuEnd = classified.getLong("classifyEndNs")
            val interval = maxOf(0L, minOf(cpuEnd, prepareEnd.get()) - maxOf(cpuStart, prepareStart.get()))
            if (label == "overlap") {
                assertTrue("The actual operations must overlap; two clients alone do not qualify", interval > 0)
                assertTrue("A real second process must be witnessed during CPU classification", npuPidAt in cpuStart..cpuEnd)
            } else { assertEquals(0L, interval); assertTrue(prepareStart.get() >= cpuDeath) }
            assertTrue(cpuDeath >= classified.getLong("releaseEndNs")); assertFalse(pidExists(cpu.pid))
            val answerStart = now(); assertTrue("CPU PID death must precede NPU answer dispatch", answerStart >= cpuDeath)
            var first = 0L; var actualGenerate = 0L; var strictHtp = false
            val stream = StringBuilder(); var pieces = 0
            val result = npu.generate(request(), ANSWER_MS, nextOwner(), onObservation = { event ->
                if (event.stage == RustInferenceWorkerStage.GENERATE_START) actualGenerate = now()
                if (event.stage == RustInferenceWorkerStage.LOAD_END)
                    strictHtp = event.loadedBackend == RustInferenceLoadedBackend.QUALCOMM_NPU
            }) { channel, text ->
                assertEquals(0, channel); assertTrue(text.isNotEmpty()); assertFalse('\uFFFD' in text)
                if (first == 0L) first = now(); stream.append(text); pieces++
            }
            val answerEnd = now(); val sample = result.text.substring(0, result.text.offsetByCodePoints(0, minOf(1000, result.text.codePointCount(0, result.text.length))))
            val rawTail = result.text.substring(result.text.offsetByCodePoints(result.text.length,
                -minOf(200, result.text.codePointCount(0, result.text.length))))
            emit(label + "_public_answer", JSONObject().put("question", QUESTION).put("sample", sample)
                .put("rawTail", rawTail).put("rawTailCodePoints", rawTail.codePointCount(0, rawTail.length))
                .put("finishReason", result.finishReason).put("outputCap", 128)
                .put("answerSystemSha256", sha(ANSWER_SYSTEM.toByteArray(Charsets.UTF_8)))
                .put("acceptedAsPass", false).put("promptTokens", result.promptTokens).put("outputTokens", result.outputTokens))
            assertTrue(strictHtp); assertTrue(pieces > 0); assertEquals(stream.toString(), result.text)
            assertEquals("", result.thinking); assertFalse(result.needsReload); assertTrue(npu.canStart())
            assertTrue(result.promptTokens in 1..RustInferenceNpuPolicy.CONTEXT && result.outputTokens in 1..128)
            assertTrue(actualGenerate >= answerStart && first in actualGenerate..answerEnd)
            assertEquals("Natural EOS required; no token/context cap or cancellation completion", "eos", result.finishReason)
            assertTrue("Exactly three complete short plain-text steps required; answer=" + JSONObject.quote(sample),
                completeThreeStepPlan(result.text))
            assertTrue("Usable fixed-public learning plan; answer=" + JSONObject.quote(sample),
                result.text.length >= 40 && Regex("\\bfraction(s)?\\b", RegexOption.IGNORE_CASE).containsMatchIn(result.text) &&
                    Regex("\\b(practice|learn|understand|start|review|solve|example|numerator|denominator)\\b", RegexOption.IGNORE_CASE).containsMatchIn(result.text))
            assertFalse("No hidden protocol or routing hint in answer", "<|" in result.text || "<think>" in result.text ||
                "</think>" in result.text || Regex("(SIMPLE|COMPLEX)\\|", RegexOption.IGNORE_CASE).containsMatchIn(result.text))
            npu.closeAndJoin(); withTimeout(3_000) { while (privatePid() != null) delay(10) }
            val npuDeath = now(); assertFalse(npu.reusable()); assertNull(privatePid())
            requireNotNull(memoryJob).cancel(); requireNotNull(memoryJob).join(); memorySamples.sample()
            val compound = (answerEnd - began) / 1_000_000
            val fields = JSONObject().put("cohort", label).put("cpuPid", cpu.pid).put("npuPid", npuPid)
                .put("cohortStartNs", began).put("cpuOperationStartNs", classified.getLong("operationStartNs"))
                .put("cpuLoadStartNs", classified.getLong("loadStartNs")).put("cpuLoadEndNs", classified.getLong("loadEndNs"))
                .put("cpuClassifyStartNs", cpuStart).put("cpuClassifyEndNs", cpuEnd)
                .put("cpuReleaseEndNs", classified.getLong("releaseEndNs")).put("cpuBinderDeathNs", cpu.binderDeathNs)
                .put("cpuProcessAbsentNs", cpuDeath)
                .put("npuPrepareStartNs", prepareStart.get()).put("npuPrepareEndNs", prepareEnd.get())
                .put("npuPidObservedNs", npuPidAt).put("npuAnswerDispatchNs", answerStart)
                .put("npuGenerateObservedNs", actualGenerate).put("npuFirstDeltaNs", first)
                .put("npuAnswerEndNs", answerEnd).put("npuDeathNs", npuDeath).put("compoundMs", compound)
                .put("cohortToNpuFirstDeltaMs", (first - began) / 1_000_000)
                .put("npuGenerateToFirstDeltaMs", (first - actualGenerate) / 1_000_000)
                .put("firstDeltaIsNotRenderedWord", true)
                .put("cpuPromptTokens", classified.getInt("promptTokens")).put("cpuOutputTokens", classified.getInt("outputTokens"))
                .put("npuPromptTokens", result.promptTokens).put("npuOutputTokens", result.outputTokens)
                .put("classifierPrepareOverlapNs", interval).put("cpuDeadBeforeNpuAnswer", true).put("bothDeadAfterCohort", true)
                .put("npuPrepareIncludesBindHashSdkInitAndLoad", true).put("residentWeightOverlapProven", false)
                .put("memorySamples", memorySamples.snapshot())
                .put("cpuSampledRssMaxKiB", classified.getLong("sampledRssMaxKiB"))
                .put("cpuMemorySampleCount", classified.getLong("memorySampleCount"))
                .put("cpuMemoryReadFailures", classified.getLong("memoryReadFailures"))
                .put("cpuMemoryFirstNs", classified.getLong("memoryFirstNs")).put("cpuMemoryLastNs", classified.getLong("memoryLastNs"))
                .put("cpuMemoryMaxGapNs", classified.getLong("memoryMaxGapNs")).put("exactPeakMemoryProven", false)
                .put("operatorExecutionProven", false).put("kernelExecutionOverlapProven", false).put("caseBodyPassed", true)
            emit(label, fields); compound
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            withContext(NonCancellable) {
                val failures = ArrayList<Throwable>()
                try { cpu.closeAndProveDeath(cancel = true) } catch (failure: Throwable) { failures.add(failure) }
                try { npu.cancelActive(); npu.closeAndJoin() } catch (failure: Throwable) { failures.add(failure) }
                try { pending?.let { withTimeout(3_000) { it.join() } }; assertNull(privatePid()) }
                catch (failure: Throwable) { failures.add(failure) }
                try { memoryJob?.cancel(); memoryJob?.join(); memorySamples.sample()
                    emit(label + "_memory_retirement", memorySamples.snapshot().put("caseBodyCompleted", primary == null)) }
                catch (failure: Throwable) { failures.add(failure) }
                if (failures.isNotEmpty()) {
                    val joined = AssertionError("Dual owned retirement was not proved", failures.first())
                    failures.drop(1).forEach(joined::addSuppressed)
                    primary?.addSuppressed(joined) ?: throw joined
                }
            }
        }
    }

    private inner class Tasker(private val cohort: String) {
        val ready = CompletableDeferred<Int>(); val classifyStarted = CompletableDeferred<Long>()
        val result = CompletableDeferred<Bundle>(); private val death = CompletableDeferred<Long>()
        var pid = -1; var binderDeathNs = 0L; private var processAbsentNs = 0L
        private var announcedClassifyNs = 0L; @Volatile private var bound = false
        private val replacementObserved = AtomicBoolean(false); private var remote: Messenger? = null
        private var binder: IBinder? = null
        private val died = IBinder.DeathRecipient {
            death.complete(now())
            Handler(Looper.getMainLooper()).post { if (bound) { app.unbindService(connection); bound = false } }
            if (!result.isCompleted) refused(AssertionError("Tasker died before its joined terminal"))
        }
        private fun refused(error: Throwable) {
            ready.completeExceptionally(error); classifyStarted.completeExceptionally(error); result.completeExceptionally(error)
        }
        private val reply = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                try {
                    assertEquals(taskerUid, message.sendingUid)
                    val b = message.data
                    val base = setOf("version", "epoch", "fixtureId", "cohort", "pid")
                    val extra = when (message.what) {
                        2 -> emptySet()
                        4 -> setOf("classifyStartNs")
                        5 -> setOf("rawHint", "operationStartNs", "loadStartNs", "loadEndNs", "classifyStartNs", "classifyEndNs", "releaseEndNs", "promptTokens", "outputTokens", "joinedRelease", "routerSystemSha256",
                            "sampledRssMaxKiB", "memorySampleCount", "memoryReadFailures", "memoryFirstNs", "memoryLastNs", "memoryMaxGapNs")
                        8 -> setOf("failure")
                        else -> error("Closed tasker event required")
                    }
                    assertEquals(base + extra, b.keySet()); assertEquals(1, b.getInt("version"))
                    assertEquals(epoch, b.getString("epoch")); assertEquals(fixture, b.getString("fixtureId"))
                    assertEquals(cohort, b.getString("cohort"))
                    val actual = b.getInt("pid"); assertTrue(actual > 0 && actual != mainPid)
                    if (pid < 0) pid = actual else assertEquals(pid, actual)
                    when (message.what) {
                        2 -> assertTrue(ready.complete(actual))
                        4 -> { assertTrue(ready.isCompleted); announcedClassifyNs = b.getLong("classifyStartNs"); assertTrue(announcedClassifyNs > 0); assertTrue(classifyStarted.complete(announcedClassifyNs)) }
                        5 -> {
                            assertTrue(classifyStarted.isCompleted); assertEquals(announcedClassifyNs, b.getLong("classifyStartNs"))
                            val times = listOf("operationStartNs", "loadStartNs", "loadEndNs", "classifyStartNs", "classifyEndNs", "releaseEndNs").map(b::getLong)
                            assertTrue(times.first() > 0 && times.zipWithNext().all { (x, y) -> y >= x })
                            assertTrue((times.last() - times.first()) / 1_000_000 <= 12_000)
                            assertTrue(b.getInt("promptTokens") > 0 && b.getInt("outputTokens") in 1..32)
                            assertTrue(b.getBoolean("joinedRelease")); assertTrue(requireNotNull(b.getString("rawHint")).length <= 96)
                            assertTrue(b.getLong("memorySampleCount") in 1..256)
                            assertTrue(b.getLong("memoryReadFailures") in 0..b.getLong("memorySampleCount"))
                            assertTrue(b.getLong("sampledRssMaxKiB") >= -1 && b.getLong("memoryFirstNs") > 0 &&
                                b.getLong("memoryLastNs") >= b.getLong("memoryFirstNs") && b.getLong("memoryMaxGapNs") >= 0)
                            assertEquals(sha(LocalTaskRouter.SYSTEM.toByteArray(Charsets.UTF_8)), b.getString("routerSystemSha256"))
                            assertTrue(result.complete(Bundle(b)))
                        }
                        8 -> error("Tasker refused: " + b.getString("failure"))
                    }
                } catch (failure: Throwable) { refused(failure) }
            }
        })
        private val connection: ServiceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    assertEquals(ComponentName(TASKER, SERVICE), name)
                    if (binder != null) { replacementObserved.set(true); error("Never adopt a replacement tasker process") }
                    binder = service
                    service.linkToDeath(died, 0); remote = Messenger(service)
                    send(1, Bundle().apply { putString("fixtureId", fixture); putString("cohort", cohort) })
                } catch (failure: Throwable) { refused(failure) }
            }
            override fun onServiceDisconnected(name: ComponentName) { /* Binder DeathRecipient supplies the proof. */ }
            override fun onBindingDied(name: ComponentName) { if (!death.isCompleted) refused(AssertionError("Binding died without Binder-death proof")) }
            override fun onNullBinding(name: ComponentName) { refused(AssertionError("Null tasker binding")) }
        }
        suspend fun bind() {
            instrumentation.runOnMainSync { bound = app.bindService(Intent().setComponent(ComponentName(TASKER, SERVICE)), connection, Context.BIND_AUTO_CREATE) }
            assertTrue(bound); withTimeout(3_000) { ready.await() }; assertTrue(pidExists(pid))
        }
        private fun send(what: Int, data: Bundle = Bundle()) {
            data.putInt("version", 1); data.putString("epoch", epoch)
            requireNotNull(remote).send(Message.obtain(null, what).apply { this.data = data; replyTo = reply })
        }
        fun start() { send(3) }
        suspend fun closeAndProveDeath(cancel: Boolean): Long {
            if (!bound && binder == null) return now()
            try {
                if (!death.isCompleted) try { send(if (cancel) 7 else 6) } catch (_: android.os.RemoteException) { /* Require death below. */ }
                val diedAt = withTimeout(3_000) { death.await() }; binderDeathNs = diedAt
                if (pid > 0) withTimeout(3_000) { while (pidExists(pid)) delay(10) }
                assertTrue(requireNotNull(binder).isBinderAlive.not()); assertFalse("A replacement tasker is not adopted", replacementObserved.get())
                if (processAbsentNs == 0L) processAbsentNs = now()
                return processAbsentNs
            } finally {
                // Unbinding alone is not retirement proof; failed evidence remains if the wait above refused.
                instrumentation.runOnMainSync { if (bound) { app.unbindService(connection); bound = false } }
            }
        }
    }

    /** Numeric-only sampled estimates. Android/HTP allocations outside these RSS fields are not accounted for. */
    private inner class MemorySamples {
        private var count = 0; private var failures = 0; private var npuReads = 0
        private var first = 0L; private var last = 0L; private var maxGap = 0L
        private var minAvailable = Long.MAX_VALUE; private var mainRss = -1L; private var npuRss = -1L
        @Synchronized fun sample() {
            if (count >= 1200) return
            val at = now(); if (first == 0L) first = at
            if (last > 0) maxGap = maxOf(maxGap, at - last)
            last = at; count++
            try {
                val memory = ActivityManager.MemoryInfo().also(app.getSystemService(ActivityManager::class.java)::getMemoryInfo)
                minAvailable = minOf(minAvailable, memory.availMem)
                mainRss = maxOf(mainRss, ownRss(mainPid))
                privatePid()?.let { npuRss = maxOf(npuRss, ownRss(it)); npuReads++ }
            } catch (_: Exception) { failures++ }
        }
        @Synchronized fun snapshot(): JSONObject = JSONObject().put("periodMs", 250).put("sampleCount", count)
            .put("readFailures", failures).put("npuRssReadCount", npuReads).put("firstNs", first).put("lastNs", last)
            .put("maximumObservedGapNs", maxGap).put("availableMemoryMinimumBytes", if (minAvailable == Long.MAX_VALUE) JSONObject.NULL else minAvailable)
            .put("mainVmRssMaximumKiB", if (mainRss < 0) JSONObject.NULL else mainRss)
            .put("npuVmRssMaximumKiB", if (npuRss < 0) JSONObject.NULL else npuRss)
            .put("exactPeak", false).put("sampledProcessMaximaAreNotSimultaneousSum", true)
            .put("htpDeviceMemoryFullyAccounted", false)
        private fun ownRss(pid: Int): Long {
            require(pid > 0)
            var size = 0; var uid: List<Int>? = null; var rss: Long? = null
            File("/proc/$pid/status").bufferedReader(Charsets.US_ASCII).use { input ->
                while (true) {
                    val line = input.readLine() ?: break; size += line.length; require(size <= 65536)
                    if (line.startsWith("Uid:")) { require(uid == null && line.matches(Regex("Uid:\\s+[0-9]+\\s+[0-9]+\\s+[0-9]+\\s+[0-9]+\\s*")))
                        uid = line.trim().split(Regex("\\s+")).drop(1).map(String::toInt) }
                    if (line.startsWith("VmRSS:")) { require(rss == null && line.matches(Regex("VmRSS:\\s+[0-9]+\\s+kB")))
                        rss = line.trim().split(Regex("\\s+"))[1].toLong() }
                }
            }
            require(uid?.all { it == Process.myUid() } == true)
            return requireNotNull(rss)
        }
    }

    private fun model(): RustInferenceWorkerModel {
        val installed = requireNotNull(LocalModelManager.installedModel(app, LocalModelCatalog.qwen35Q4Text.id))
        assertEquals("", installed.projectorPath)
        val file = File(installed.modelPath).canonicalFile
        assertEquals(File(app.noBackupFilesDir.canonicalFile, "local-vision/${RustInferenceNpuPolicy.DIRECTORY}/${RustInferenceNpuPolicy.FILE}"), file)
        assertTrue(file.isFile); assertEquals(RustInferenceNpuPolicy.BYTES, file.length())
        return RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT, file.path, "", requireNotNull(file.parentFile).path,
            RustInferenceWorkerBackend.QUALCOMM_NPU, RustInferenceWorkerCache.DENSE)
    }
    private fun request() = model().let { RustInferenceWorkerRequest(it.profile, it.model, it.projector, it.originalAssets,
        ANSWER_SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, QUESTION)), 128,
        sampler = RustInferenceWorkerSampler(temperature = 0.55f, presencePenalty = 0f, seed = 5901), backend = it.backend, cache = it.cache) }
    private fun privatePid(): Int? = app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        .filter { it.uid == Process.myUid() && it.processName == app.packageName + ":inference" }
        .also { assertTrue(it.size <= 1) }.singleOrNull()?.pid
    private suspend fun awaitPrivatePid(): Int = withTimeout(3_000) {
        var pid = privatePid(); while (pid == null) { delay(10); pid = privatePid() }; requireNotNull(pid)
    }
    private fun pidExists(pid: Int): Boolean {
        require(pid > 0 && pid != mainPid)
        return try { Os.kill(pid, 0); true } catch (error: ErrnoException) {
            when (error.errno) { OsConstants.ESRCH -> false; OsConstants.EPERM -> true; else -> throw error }
        }
    }
    private fun emit(case: String, value: JSONObject) {
        value.put("case", case).put("fixtureId", fixture).put("pairEpoch", epoch).put("syntheticOnly", true)
            .put("requiresJUnitAndDualCleanupPass", true).put("normalOneModelPolicyChanged", false)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59PublicOverlap", value.toString()) })
    }
    private companion object {
        const val TASKER = "com.plasticbuild.ripple.qa59tasker"
        const val SERVICE = "com.plasticbuild.ripple.overlap.PublicTaskerService"
        const val TASKER_CERT = "7c25ceb0066afbf312a12f56e25b3660904ad857b7ba9f56780dc4abd516aff5"
        const val QUESTION = "Give a three-step plan for learning fractions."
        const val ANSWER_SYSTEM = "Answer with exactly three short numbered steps, one complete sentence per line, " +
            "using 1. 2. 3. and at most 60 words total. Give practical actions for learning fractions. " +
            "Use plain text, no introduction or extra text, and finish every sentence."
        fun completeThreeStepPlan(answer: String): Boolean {
            val lines = answer.trim().lines().map(String::trim).filter(String::isNotEmpty)
            if (lines.size != 3 || answer.trim().split(Regex("\\s+")).size > 60) return false
            if ("..." in answer || '\u2026' in answer || Regex("[`*#<>]").containsMatchIn(answer)) return false
            return lines.withIndex().all { (index, line) ->
                val prefix = "${index + 1}. "
                if (!line.startsWith(prefix)) false else {
                    val body = line.removePrefix(prefix)
                    body.split(Regex("\\s+")).size >= 3 && body.lastOrNull() in listOf('.', '!', '?') &&
                        Regex("[A-Za-z]").containsMatchIn(body) &&
                        !Regex("(?:^|\\s)[0-9]+[.)]\\s").containsMatchIn(body)
                }
            }
        }
        const val PREPARE_MS = 60_000L
        const val ANSWER_MS = 60_000L
        val owners = AtomicLong(590159100)
        fun nextOwner(): Long = owners.addAndGet(2)
        fun now(): Long = SystemClock.elapsedRealtimeNanos()
        fun sha(raw: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(raw))
        fun hex(raw: ByteArray): String = raw.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
