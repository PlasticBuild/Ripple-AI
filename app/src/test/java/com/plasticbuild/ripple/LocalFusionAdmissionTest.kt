package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Pure admission sequencing; release/re-read are counted fakes, never estimated RAM. */
class LocalFusionAdmissionTest {
    private val mib = 1024L * 1024L
    private val installed = setOf("qwen35_2b_q4", "max_quality", "ultra_quality")
    private val withSmallest = installed + LocalModelCatalog.smallestProfile.id
    private fun res(bytes: Long?, thermal: Int = 0) = LocalDeviceResources(bytes, false, true, 100, false, thermal, true)
    private fun mibs(value: Long) = res(value * mib)
    private class Calls { var releases = 0; var reads = 0 }

    private suspend fun admit(first: LocalDeviceResources, calls: Calls, packs: Set<String> = installed,
        resident: String? = "max_quality", release: (suspend () -> Boolean)? = { true },
        after: () -> LocalDeviceResources = { fail("No re-read expected"); error("unreachable") }) =
        LocalFusionAdmission.choose(packs, LocalModelTask.CHAT, first, resident, "max_quality", false,
            LocalTextRequestNeed.EVERYDAY, release?.let { r -> { calls.releases++; r() } },
            { calls.reads++; after() })

    @Test fun fittingWarmReuseNeverReleasesOrRereads() = runBlocking {
        val reserve = requireNotNull(LocalFusionPolicy.requiredBytes("max_quality", LocalModelTask.CHAT, "max_quality"))
        val calls = Calls()
        assertEquals("max_quality", admit(res(reserve), calls, release = { fail("No release"); false }).choice?.profileId)
        assertEquals(0, calls.releases); assertEquals(0, calls.reads)
    }

    @Test fun r11ShortfallReleasesOnceThenUsesMeasuredColdBudget() = runBlocking {
        val calls = Calls()
        val out = admit(mibs(2968), calls, after = { assertEquals(1, calls.releases); mibs(6000) })
        assertEquals("max_quality", out.choice?.profileId)
        assertEquals(1, calls.releases); assertEquals(1, calls.reads)
    }

    @Test fun measuredStillShortReportsFinalColdSnapshotWithoutCredit() = runBlocking {
        val calls = Calls()
        val r = requireNotNull(admit(mibs(2968), calls, after = { mibs(3300) }).rejection)
        assertEquals(LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY, r.reason)
        assertEquals(3300 * mib, r.availableBytes); assertEquals(4000 * mib, r.requiredBytes)
        assertFalse(r.sameModelWarm); assertTrue(r.afterIdleRelease)
        assertTrue(r.message().contains("after releasing the idle local model"))
        assertEquals(1, calls.releases); assertEquals(1, calls.reads)
    }

    @Test fun noIdleWorkerOrRefusedReleaseKeepsTheOriginalSnapshotWithoutRetry() = runBlocking {
        for (resident in listOf(null, "max_quality")) {
            val calls = Calls()
            val first = if (resident == null) mibs(3213) else mibs(2968)
            val r = requireNotNull(admit(first, calls, resident = resident, release = { false }).rejection)
            assertEquals(first.availableBytes, r.availableBytes)
            assertEquals(resident != null, r.sameModelWarm); assertFalse(r.afterIdleRelease)
            assertEquals(1, calls.releases); assertEquals(0, calls.reads)
        }
    }

    @Test fun unconfirmedCloseFailurePropagatesWithoutRereadOrRetry() {
        val calls = Calls()
        val failure = runCatching { runBlocking {
            admit(mibs(2968), calls, release = { throw IOException("Local AI has not finished releasing this model.") })
        } }.exceptionOrNull()
        assertTrue(failure is IOException); assertEquals(1, calls.releases); assertEquals(0, calls.reads)
    }

    @Test fun callersThatDidNotOptInNeverRelease() = runBlocking {
        val calls = Calls()
        val out = admit(mibs(2968), calls, release = null)
        assertNull(out.choice); assertTrue(requireNotNull(out.rejection).sameModelWarm)
        assertEquals(0, calls.releases); assertEquals(0, calls.reads)
    }

    @Test fun initialUnknownZeroNegativeOrSevereNeverRetire() = runBlocking {
        val cases = listOf(res(null) to LocalModelAdmissionRejection.Reason.UNKNOWN_MEMORY,
            res(0L) to LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY, // existing rejection() mapping, unchanged
            res(-1L) to LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY,
            res(900 * mib, PowerManager.THERMAL_STATUS_SEVERE) to LocalModelAdmissionRejection.Reason.SEVERE_HEAT)
        for ((first, reason) in cases) {
            val calls = Calls()
            val out = admit(first, calls, release = { fail("Must not retire"); false })
            assertNull(out.choice); assertEquals(reason, out.rejection?.reason)
            assertEquals(first.availableBytes, out.rejection?.availableBytes); assertFalse(requireNotNull(out.rejection).afterIdleRelease)
            assertEquals(0, calls.releases); assertEquals(0, calls.reads)
        }
    }

    @Test fun postReleaseUnknownZeroOrNegativeIsUnknownAndNeverSmallestPack() = runBlocking {
        // Control: choose() itself admits the smallest pack on unknown RAM; the helper must not reach it.
        assertEquals(LocalModelCatalog.smallestProfile.id,
            LocalFusionPolicy.choose(withSmallest, LocalModelTask.CHAT, res(null))?.profileId)
        assertNull(LocalFusionPolicy.choose(withSmallest, LocalModelTask.CHAT, mibs(900)))
        for (after in listOf(res(null), res(0L), res(-1L))) {
            val calls = Calls()
            val out = admit(mibs(900), calls, packs = withSmallest, after = { after })
            assertNull(out.choice)
            val r = requireNotNull(out.rejection)
            assertEquals(LocalModelAdmissionRejection.Reason.UNKNOWN_MEMORY, r.reason)
            assertNull(r.availableBytes); assertTrue(r.afterIdleRelease)
            assertEquals(1, calls.releases); assertEquals(1, calls.reads)
        }
    }

    @Test fun newlyHotAfterReleaseRefusesWithFinalSnapshot() = runBlocking {
        val calls = Calls()
        val r = requireNotNull(admit(mibs(2968), calls,
            after = { res(6000 * mib, PowerManager.THERMAL_STATUS_SEVERE) }).rejection)
        assertEquals(LocalModelAdmissionRejection.Reason.SEVERE_HEAT, r.reason)
        assertEquals(6000 * mib, r.availableBytes)
        assertEquals(1, calls.releases); assertEquals(1, calls.reads)
    }

    @Test fun cancellationBeforeReleaseNeverRetires() {
        val calls = Calls()
        val failure = runCatching { runBlocking {
            coroutineContext.job.cancel()
            admit(mibs(2968), calls, release = { fail("Cancelled before release"); true })
        } }.exceptionOrNull()
        assertTrue(failure is CancellationException); assertEquals(0, calls.releases); assertEquals(0, calls.reads)
    }

    @Test fun cancellationDuringReleaseSkipsRereadAndRetry() {
        val calls = Calls()
        val failure = runCatching { runBlocking {
            admit(mibs(2968), calls, release = { currentCoroutineContext().job.cancel(); true })
        } }.exceptionOrNull()
        assertTrue(failure is CancellationException); assertEquals(1, calls.releases); assertEquals(0, calls.reads)
    }

    @Test fun cancellationDuringRereadReturnsNoChoice() {
        val calls = Calls()
        val failure = runCatching { runBlocking {
            val job = coroutineContext.job
            admit(mibs(2968), calls, after = { job.cancel(); mibs(6000) })
        } }.exceptionOrNull()
        assertTrue(failure is CancellationException); assertEquals(1, calls.releases); assertEquals(1, calls.reads)
    }
}

/** Real runtime fields and client Messenger CLOSE/CLOSED handshake; no JNI, model allocation or SharedMemory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class LocalIdleAdmissionReleaseTest {
    private val runtime = LocalVisionRuntime
    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val task = scope.async(start = CoroutineStart.UNDISPATCHED, block = block)
            var steps = 0
            while (!task.isCompleted && steps++ < 1000) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); delay(1)
            }
            check(task.isCompleted); task.await()
        } finally { scope.cancel(); idle() }
    }

    /** 0 acknowledges CLOSE, 1 never acknowledges, 2 holds CLOSED until [ack]. */
    private class Child(private val closeMode: Int = 0) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        var closes = 0
        private var pending: Pair<Messenger, Long>? = null
        private fun reply(to: Messenger, what: Int, epoch: Long) = to.send(Message.obtain(null, what).apply {
            data = Bundle().apply {
                putInt("version", RustInferenceWorkerProtocol.VERSION)
                putLong("epoch", epoch); putLong("request", 0); putBoolean("retired", true)
            }
        })
        val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                val epoch = message.data.getLong("epoch")
                when (message.what) {
                    RustInferenceWorkerProtocol.HELLO -> reply(message.replyTo, RustInferenceWorkerProtocol.READY, epoch)
                    RustInferenceWorkerProtocol.CLOSE -> {
                        closes++
                        when (closeMode) {
                            0 -> reply(message.replyTo, RustInferenceWorkerProtocol.CLOSED, epoch)
                            2 -> pending = message.replyTo to epoch
                        }
                    }
                }
            }
        })
        fun ack() { pending?.let { (to, epoch) -> reply(to, RustInferenceWorkerProtocol.CLOSED, epoch) }; pending = null }
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            Handler(Looper.getMainLooper()).post { connection.onServiceConnected(requireNotNull(intent.component), endpoint.binder) }
            return true
        }
        override fun unbindService(connection: ServiceConnection) = Unit
    }

    private fun boundClient(child: Child) = RustInferenceWorkerClient(child).also {
        it.javaClass.getDeclaredMethod("ensureBound").apply { isAccessible = true }.invoke(it); idle()
        assertTrue(it.canStart())
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun withIdleRuntime(client: RustInferenceWorkerClient, block: suspend (AtomicReference<Any?>) -> Unit) {
        val loaded = field(runtime, "loadedModel").get(runtime) as AtomicReference<Any?>
        val owners = listOf("generationOwner", "activeBackground", "experimentalOwner")
            .map { field(runtime, it).get(runtime) as AtomicReference<Any?> }
        val active = field(runtime, "activeRequest").get(runtime) as AtomicLong
        val clientField = field(runtime, "inferenceClient"); val identityField = field(runtime, "inferenceIdentity")
        val before = listOf(loaded.get(), clientField.get(runtime), identityField.get(runtime), active.get()) + owners.map { it.get() }
        val label = runtime.javaClass.declaredClasses.single { it.simpleName == "LoadedModel" }.declaredConstructors.single()
            .apply { isAccessible = true }.newInstance("/packs/revision-a/weights.gguf", "/packs/revision-a/projector.gguf", 11L)
        try {
            owners.forEach { it.set(null) }; active.set(0L)
            loaded.set(label); clientField.set(runtime, client)
            block(loaded)
        } finally {
            loaded.set(before[0]); clientField.set(runtime, before[1]); identityField.set(runtime, before[2])
            active.set(before[3] as Long); owners.forEachIndexed { i, owner -> owner.set(before[4 + i]) }
        }
    }

    @Test fun joinedClosedReleaseClearsTheResidentOwnerTogether() = onMain {
        val child = Child(); val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            assertTrue(runtime.releaseIdleWorkerForAdmission())
            assertEquals(1, child.closes)
            assertNull(field(runtime, "inferenceClient").get(runtime)); assertNull(loaded.get())
            assertFalse(client.reusable())
        }
    }

    @Test fun retiredConversationWitnessRequiresExactOwnerClientAndGenerationBeforeJoinedRelease() = onMain {
        val child = Child(); val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            val owner = LocalInferenceConversationOwner()
            val label = requireNotNull(loaded.get())
            field(label, "conversationOwner").set(label, owner)
            assertNull(runtime.captureRetirement(LocalInferenceConversationOwner()))
            val witness = requireNotNull(runtime.captureRetirement(owner))
            assertTrue(runtime.retiredWorkerMatches(witness, LocalModelFiles("/packs/revision-a/weights.gguf", "/packs/revision-a/projector.gguf")))
            assertFalse(runtime.retiredWorkerMatches(witness, LocalModelFiles("/packs/replacement/weights.gguf", "/packs/revision-a/projector.gguf")))
            val replacement = boundClient(Child())
            try {
                field(runtime, "inferenceClient").set(runtime, replacement)
                assertFalse(runtime.releaseRetiredWorker(witness))
                assertEquals(0, child.closes)
            } finally {
                field(runtime, "inferenceClient").set(runtime, client)
                replacement.closeAndJoin()
            }
            assertTrue(runtime.releaseRetiredWorker(witness))
            assertEquals(1, child.closes)
            assertNull(loaded.get()); assertNull(field(runtime, "inferenceClient").get(runtime))
        }
    }

    @Test fun staleWitnessCannotCloseANewerSamePathGenerationOrCancelAnActiveRequest() = onMain {
        val child = Child(); val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            val owner = LocalInferenceConversationOwner()
            val old = requireNotNull(loaded.get())
            field(old, "conversationOwner").set(old, owner)
            val witness = requireNotNull(runtime.captureRetirement(owner))
            val ctor = old.javaClass.declaredConstructors.single().apply { isAccessible = true }
            loaded.set(ctor.newInstance("/packs/revision-a/weights.gguf", "/packs/revision-a/projector.gguf", 12L))
            assertFalse(runtime.releaseRetiredWorker(witness))
            loaded.set(old)
            val active = field(runtime, "activeRequest").get(runtime) as AtomicLong
            active.set(12L)
            assertFalse(runtime.releaseRetiredWorker(witness))
            assertEquals(0, child.closes); assertTrue(client.reusable())
            active.set(0L)
        }
        client.closeAndJoin()
    }

    @Test fun unconfirmedCloseKeepsThePoisonedOwnerAndPropagates() = onMain {
        val child = Child(closeMode = 1); val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            val label = loaded.get()
            val failure = runCatching { runtime.releaseIdleWorkerForAdmission() }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1, child.closes)
            assertSame(client, field(runtime, "inferenceClient").get(runtime)); assertSame(label, loaded.get())
            assertFalse(client.reusable())
        }
    }

    @Test fun cancellationWhileAwaitingClosedStillFinishesJoinedCleanupThenCancels() = onMain {
        val child = Child(closeMode = 2); val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            val owner = Job()
            val release = CoroutineScope(currentCoroutineContext() + owner)
                .async(start = CoroutineStart.UNDISPATCHED) { runtime.releaseIdleWorkerForAdmission() }
            var steps = 0
            while (child.closes == 0 && steps++ < 200) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); delay(1) }
            assertEquals(1, child.closes); assertFalse(release.isCompleted)
            owner.cancel()
            child.ack(); idle()
            assertTrue(runCatching { release.await() }.exceptionOrNull() is CancellationException)
            assertNull(field(runtime, "inferenceClient").get(runtime)); assertNull(loaded.get())
            assertFalse((field(runtime, "mutex").get(runtime) as Mutex).isLocked)
        }
    }

    @Test fun cancellationBeforeTryLockSendsNoClose() = onMain {
        val child = Child(); val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            val failure = runCatching {
                withContext(Job()) { coroutineContext.job.cancel(); runtime.releaseIdleWorkerForAdmission() }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, child.closes); assertSame(client, field(runtime, "inferenceClient").get(runtime))
            assertNotNull(loaded.get()); assertTrue(client.reusable())
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun busyOrPreparingOwnersAreNeitherCancelledNorClosed() = onMain {
        for (kind in 0..6) {
            val child = Child(); val client = boundClient(child)
            withIdleRuntime(client) { loaded ->
                val mutex = field(runtime, "mutex").get(runtime) as Mutex
                val preparation = field(runtime, "manualPreparation").get(runtime)
                val changes = field(preparation, "changes").get(preparation) as kotlinx.coroutines.flow.MutableStateFlow<LocalModelPreparationState>
                val beforePreparation = changes.value
                val owner = client.javaClass.declaredClasses.single { it.simpleName == "RequestOwner" }
                    .declaredConstructors.single().apply { isAccessible = true }.newInstance(11L)
                try {
                    when (kind) {
                        0 -> assertTrue(mutex.tryLock())
                        1 -> (field(runtime, "activeRequest").get(runtime) as AtomicLong).set(12L)
                        2 -> (field(runtime, "generationOwner").get(runtime) as AtomicReference<Any?>).set(Any())
                        3 -> (field(runtime, "activeBackground").get(runtime) as AtomicReference<Any?>).set(Any())
                        4 -> (field(runtime, "experimentalOwner").get(runtime) as AtomicReference<Any?>).set(Any())
                        5 -> changes.value = LocalModelPreparationState("max_quality", LocalModelPreparationPhase.LOADING)
                        6 -> field(client, "preparing").set(client, owner)
                    }
                    assertFalse(runtime.releaseIdleWorkerForAdmission())
                    idle()
                    assertEquals(0, child.closes)
                    assertSame(client, field(runtime, "inferenceClient").get(runtime)); assertNotNull(loaded.get())
                    assertFalse((field(owner, "cancelled").get(owner) as java.util.concurrent.atomic.AtomicBoolean).get())
                } finally {
                    if (kind == 0) mutex.unlock()
                    changes.value = beforePreparation
                    field(client, "preparing").set(client, null)
                }
            }
            client.closeAndJoin()
        }
    }

    @Test fun queuedRuntimeWorkWaitsForClosedAndMatchingCleanup() = onMain {
        val child = Child(closeMode = 2)
        val client = boundClient(child)
        withIdleRuntime(client) { loaded ->
            val mutex = field(runtime, "mutex").get(runtime) as Mutex
            val release = async(start = CoroutineStart.UNDISPATCHED) { runtime.releaseIdleWorkerForAdmission() }
            var entered = false
            val contender = async(start = CoroutineStart.UNDISPATCHED) {
                mutex.lock()
                try {
                    entered = true
                    assertNull(field(runtime, "inferenceClient").get(runtime))
                    assertNull(loaded.get())
                } finally { mutex.unlock() }
            }
            try {
                var steps = 0
                while (child.closes == 0 && steps++ < 200) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); delay(1)
                }
                assertEquals(1, child.closes)
                assertFalse(release.isCompleted)
                assertFalse(contender.isCompleted)
                assertFalse(entered)
                assertTrue(mutex.isLocked)
                assertSame(client, field(runtime, "inferenceClient").get(runtime))
                assertNotNull(loaded.get())
                child.ack(); idle()
                assertTrue(release.await())
                contender.await()
                assertTrue(entered)
                assertFalse(mutex.isLocked)
            } finally {
                child.ack(); idle()
                withContext(kotlinx.coroutines.NonCancellable) { release.join(); contender.join() }
            }
        }
    }

    @Test fun joinedReleaseLeavesColdRoutingBudgetInEffect() = onMain {
        val child = Child(); val client = boundClient(child)
        withIdleRuntime(client) {
            assertTrue(runtime.releaseIdleWorkerForAdmission())
            assertNull(field(runtime, "inferenceClient").get(runtime))
            val resources = LocalDeviceResources(3000L * 1024 * 1024, false, true, 100, false, 0, true)
            assertNull(LocalFusionPolicy.choose(setOf("max_quality"), LocalModelTask.CHAT, resources, "max_quality"))
            assertTrue(LocalFusionPolicy.rejection(setOf("max_quality"), resources).message().contains("cold-load requirement 5600 MiB"))
        }
    }
}
