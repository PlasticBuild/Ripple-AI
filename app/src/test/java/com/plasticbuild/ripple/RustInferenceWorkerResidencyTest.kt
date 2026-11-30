package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** Real client Handler/connection state; no JNI, model allocation or SharedMemory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RustInferenceWorkerResidencyTest {
    private val model = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
        "/packs/revision-a/weights.gguf", "", "/packs/revision-a", RustInferenceWorkerBackend.CPU)
    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val task = scope.async(start = CoroutineStart.UNDISPATCHED, block = block)
            var steps = 0
            while (!task.isCompleted && steps++ < 1000) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); delay(1)
            }
            check(task.isCompleted); task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private class Child : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                if (message.what == RustInferenceWorkerProtocol.HELLO || message.what == RustInferenceWorkerProtocol.CLOSE)
                    message.replyTo.send(Message.obtain(null, if (message.what == RustInferenceWorkerProtocol.HELLO)
                        RustInferenceWorkerProtocol.READY else RustInferenceWorkerProtocol.CLOSED).apply {
                        data = Bundle().apply {
                            putInt("version", RustInferenceWorkerProtocol.VERSION)
                            putLong("epoch", message.data.getLong("epoch")); putLong("request", 0)
                            putBoolean("retired", true)
                        }
                    })
            }
        })
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            Handler(Looper.getMainLooper()).post { connection.onServiceConnected(requireNotNull(intent.component), endpoint.binder) }
            return true
        }
        override fun unbindService(connection: ServiceConnection) = Unit
    }
    private inner class Fixture(private val prepare: Boolean = false, private val loaded: RustInferenceWorkerModel = model) {
        val client = RustInferenceWorkerClient(Child())
        val id = 101L
        val owner: Any
        val call: Any
        init {
            client.javaClass.getDeclaredMethod("ensureBound").apply { isAccessible = true }.invoke(client)
            shadowOf(Looper.getMainLooper()).idle()
            val ownerClass = client.javaClass.declaredClasses.single { it.simpleName == "RequestOwner" }
            owner = ownerClass.declaredConstructors.single().apply { isAccessible = true }.newInstance(11L)
            val callClass = client.javaClass.declaredClasses.single { it.simpleName == "Call" }
            val delta: (Int, String) -> Unit = { _, _ -> }
            call = callClass.declaredConstructors.single().apply { isAccessible = true }.newInstance(id, owner, delta, null, prepare)
            field(call, "model").set(call, loaded)
            field(client, "active").set(client, call)
        }
        fun terminal(code: Int = RustInferenceWorkerProtocol.OK, needsReload: Boolean = false,
            retired: Boolean = true, epochOffset: Long = 0, request: Long = id, includeReload: Boolean = true,
            modelRetained: Boolean? = null) {
            (field(client, "reply").get(client) as Messenger).send(Message.obtain(null, RustInferenceWorkerProtocol.TERMINAL).apply {
                data = Bundle().apply {
                    putInt("version", RustInferenceWorkerProtocol.VERSION)
                    putLong("epoch", field(client, "epoch").getLong(client) + epochOffset); putLong("request", request)
                    putBoolean("retired", retired); putInt("code", code)
                    modelRetained?.let { putBoolean("modelRetained", it) }
                    if (prepare) putBoolean("prepared", true) else {
                        putString("finishReason", "stop"); putInt("promptTokens", 5); putInt("outputTokens", 2)
                        if (includeReload) putBoolean("needsReload", needsReload)
                    }
                }
            })
            shadowOf(Looper.getMainLooper()).idle()
        }
        suspend fun joined() {
            try { (field(call, "result").get(call) as CompletableDeferred<*>).await() }
            finally {
                assertTrue((field(call, "retired").get(call) as CompletableDeferred<*>).isCompleted)
                client.javaClass.getDeclaredMethod("finishCall", call.javaClass).apply { isAccessible = true }.invoke(client, call)
            }
        }
    }

    @Test fun explicitRetainedStopAcknowledgementRestoresExactWarmCreditOnlyAfterJoin() = onMain {
        for (code in listOf(RustInferenceWorkerProtocol.CANCELLED, RustInferenceWorkerProtocol.TIMEOUT,
            RustInferenceWorkerProtocol.NATIVE_FAILED)) {
            val f = Fixture()
            if (code == RustInferenceWorkerProtocol.CANCELLED) f.client.cancelRequest(11L)
            f.terminal(code = code, modelRetained = true)
            assertFalse(f.client.hasResidentModel(model))
            runCatching { f.joined() }
            assertTrue(f.client.hasResidentModel(model, 11L))
            assertFalse(f.client.hasResidentModel(model, 12L))
        }
        val explicitUnloaded = Fixture(); explicitUnloaded.terminal(modelRetained = false); explicitUnloaded.joined()
        assertFalse(explicitUnloaded.client.hasResidentModel(model))
        for (code in listOf(RustInferenceWorkerProtocol.INVALID, RustInferenceWorkerProtocol.BUSY)) {
            val invalid = Fixture(); invalid.terminal(code = code, modelRetained = true)
            assertFalse(invalid.client.hasResidentModel(model))
            assertFalse((field(invalid.call, "retired").get(invalid.call) as CompletableDeferred<*>).isCompleted)
        }
    }

    @Test fun onlyTheExactSuccessfulIdleModelCanReduceColdAdmission() = onMain {
        for (loaded in listOf(model, model.copy(backend = RustInferenceWorkerBackend.VULKAN))) {
            RustInferenceWorkerProtocol.validate(loaded)
            for (prepare in listOf(false, true)) {
                val f = Fixture(prepare, loaded)
                assertFalse(f.client.hasResidentModel(loaded))
                f.terminal(); assertFalse(f.client.hasResidentModel(loaded))
                f.joined(); assertTrue(f.client.hasResidentModel(loaded))
                assertFalse(RustInferenceWorkerClient(Child()).hasResidentModel(loaded))
                for (other in listOf(loaded.copy(model = "/packs/revision-b/weights.gguf"), loaded.copy(model = "/packs/other/weights.gguf"),
                    loaded.copy(originalAssets = "/other-metadata"), loaded.copy(projector = "/packs/projector.gguf"),
                    loaded.copy(profile = RustInferenceWorkerProfile.LLAMA32ONE)) +
                    RustInferenceWorkerBackend.entries.filter { it != loaded.backend }.map { loaded.copy(backend = it) })
                    assertFalse(f.client.hasResidentModel(other))
            }
        }
        val npuModel = model.copy(backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
        val npu = Fixture(loaded = npuModel); npu.terminal(); npu.joined()
        assertFalse(npu.client.hasResidentModel(npuModel))
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(model.copy(backend = RustInferenceWorkerBackend.AUTOMATIC))
        }
        assertEquals(listOf(RustInferenceWorkerCache.DENSE), RustInferenceWorkerCache.entries.toList())
    }

    @Test fun failedReloadMalformedCancelledAndUncorrelatedTerminalsCannotSupplyCredit() = onMain {
        for (kind in 0..5) {
            val f = Fixture()
            when (kind) {
                0 -> f.terminal(code = RustInferenceWorkerProtocol.NATIVE_FAILED)
                1 -> f.terminal(needsReload = true)
                2 -> f.terminal(includeReload = false)
                3 -> { f.client.cancelRequest(11L); f.terminal() }
                4 -> f.terminal(epochOffset = 1L)
                5 -> f.terminal(request = f.id + 1)
            }
            assertFalse(f.client.hasResidentModel(model))
            if ((field(f.call, "result").get(f.call) as CompletableDeferred<*>).isCompleted)
                runCatching { f.joined() }
            assertFalse(f.client.hasResidentModel(model))
        }
        val failedPrepare = Fixture(true); failedPrepare.terminal(code = RustInferenceWorkerProtocol.NATIVE_FAILED)
        runCatching { failedPrepare.joined() }
        assertFalse(failedPrepare.client.hasResidentModel(model))
        val notJoined = Fixture(); notJoined.terminal(retired = false)
        assertFalse(notJoined.client.hasResidentModel(model))
    }

    @Test fun activePreparationConnectionLossDeathAndCloseInvalidateWarmReuse() = onMain {
        for (kind in 0..4) {
            val f = Fixture(); f.terminal(); f.joined(); assertTrue(f.client.hasResidentModel(model))
            when (kind) {
                0 -> field(f.client, "active").set(f.client, f.call)
                1 -> field(f.client, "preparing").set(f.client, f.owner)
                2 -> f.client.javaClass.getDeclaredMethod("connectionLost").apply { isAccessible = true }.invoke(f.client)
                3 -> { (field(f.client, "remoteDeath").get(f.client) as IBinder.DeathRecipient).binderDied(); shadowOf(Looper.getMainLooper()).idle() }
                4 -> f.client.closeAndJoin()
            }
            assertFalse(f.client.hasResidentModel(model))
        }
    }

    @Test fun photoPackWarmWitnessIsBoundToItsExactSuccessfulGenerationAndLosesCreditOnClose() = onMain {
        val photo = model.copy(profile = RustInferenceWorkerProfile.HIGH_QUALITY, projector = "/packs/revision-a/projector.gguf")
        val f = Fixture(loaded = photo)
        assertFalse(f.client.hasResidentModel(photo, 11L))
        f.terminal(); f.joined()
        assertTrue(f.client.hasResidentModel(photo, 11L))
        assertFalse(f.client.hasResidentModel(photo, 10L))
        assertFalse(f.client.hasResidentModel(photo, 0L))
        assertFalse(f.client.hasResidentModel(photo.copy(model = "/packs/revision-b/weights.gguf"), 11L))
        assertFalse(f.client.hasResidentModel(photo.copy(projector = "/packs/revision-b/projector.gguf"), 11L))
        assertFalse(f.client.hasResidentModel(photo.copy(backend = RustInferenceWorkerBackend.VULKAN), 11L))
        val installed = setOf("high_quality", "max_quality", "ultra_quality")
        val resources = LocalDeviceResources(3000L * 1024 * 1024, false, true, 100, false, 0, true)
        fun choose(warm: Boolean) = LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, resources, "max_quality",
            verifiedResidentProfileId = "max_quality".takeIf { warm })
        assertNull(choose(false))
        assertEquals("max_quality", choose(f.client.hasResidentModel(photo, 11L))?.profileId)
        f.client.closeAndJoin()
        assertNull(choose(f.client.hasResidentModel(photo, 11L)))
    }

    @Test fun photoPrepareTerminalMustBeJoinedSuccessfulAndMatchTheExactOwnerBeforeWarmReuse() = onMain {
        val photo = model.copy(profile = RustInferenceWorkerProfile.MAX_QUALITY, projector = "/packs/revision-a/projector.gguf")
        val prepared = Fixture(prepare = true, loaded = photo)
        assertFalse(prepared.client.hasResidentModel(photo, 11L))
        prepared.terminal()
        assertFalse("A terminal callback without joined client ownership is insufficient", prepared.client.hasResidentModel(photo, 11L))
        prepared.joined()
        assertTrue(prepared.client.hasResidentModel(photo, 11L))
        assertFalse(prepared.client.hasResidentModel(photo, 12L))
        assertFalse(prepared.client.hasResidentModel(photo, 0L))
        assertFalse(prepared.client.hasResidentModel(photo.copy(projector = "/other/projector.gguf"), 11L))
        assertFalse(prepared.client.hasResidentModel(photo.copy(backend = RustInferenceWorkerBackend.VULKAN), 11L))
        prepared.client.closeAndJoin()
        assertFalse(prepared.client.hasResidentModel(photo, 11L))
        val failed = Fixture(prepare = true, loaded = photo)
        failed.terminal(code = RustInferenceWorkerProtocol.NATIVE_FAILED)
        runCatching { failed.joined() }
        assertFalse(failed.client.hasResidentModel(photo, 11L))
    }

    @Test fun aPreparingOrFailedPhotoGenerationCannotSupplyOwnerBoundWarmCredit() = onMain {
        val photo = model.copy(profile = RustInferenceWorkerProfile.HIGH_QUALITY, projector = "/packs/revision-a/projector.gguf")
        for (kind in 0..3) {
            val f = Fixture(loaded = photo)
            when (kind) {
                0 -> { f.terminal(); f.joined(); field(f.client, "preparing").set(f.client, f.owner) }
                1 -> { f.terminal(needsReload = true); f.joined() }
                2 -> { f.client.cancelRequest(11L); f.terminal(); runCatching { f.joined() } }
                3 -> { f.terminal(code = RustInferenceWorkerProtocol.NATIVE_FAILED); runCatching { f.joined() } }
            }
            assertFalse(f.client.hasResidentModel(photo, 11L))
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun refusedSamePathDispatchRestoresOnlyTheCurrentOwnersAuthenticatedIdlePredecessor() = onMain {
        val runtime = LocalVisionRuntime
        val loaded = field(runtime, "loadedModel").get(runtime) as java.util.concurrent.atomic.AtomicReference<Any?>
        val generation = field(runtime, "generationOwner").get(runtime) as java.util.concurrent.atomic.AtomicReference<Any?>
        val active = field(runtime, "activeRequest").get(runtime) as java.util.concurrent.atomic.AtomicLong
        val clientField = field(runtime, "inferenceClient")
        val beforeLoaded = loaded.get(); val beforeGeneration = generation.get()
        val beforeActive = active.get(); val beforeClient = clientField.get(runtime)
        val loadedClass = runtime.javaClass.declaredClasses.single { it.simpleName == "LoadedModel" }
        val ownerClass = runtime.javaClass.declaredClasses.single { it.simpleName == "GenerationOwner" }
        val restore = runtime.javaClass.declaredMethods.single { it.name == "restoreProvenWarmPredecessor" }.apply { isAccessible = true }
        try {
            for (kind in 0..7) {
                val photo = model.copy(profile = RustInferenceWorkerProfile.HIGH_QUALITY, projector = "/packs/revision-a/projector.gguf")
                val f = Fixture(loaded = photo); f.terminal(); f.joined()
                fun label(path: String, projector: String, request: Long) = loadedClass.declaredConstructors.single()
                    .apply { isAccessible = true }.newInstance(path, projector, request)
                val current = label(photo.model, photo.projector, 22L)
                val prior = label(photo.model, if (kind == 2) "/other/projector.gguf" else photo.projector,
                    if (kind == 7) 12L else 11L)
                val owner = ownerClass.declaredConstructors.single().apply { isAccessible = true }
                    .newInstance(22L, kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
                loaded.set(current); generation.set(owner); active.set(22L); clientField.set(runtime, f.client)
                when (kind) {
                    1 -> (field(owner, "cancelled").get(owner) as java.util.concurrent.atomic.AtomicBoolean).set(true)
                    3 -> active.set(23L)
                    4 -> f.client.closeAndJoin()
                    5 -> loaded.set(label(photo.model, photo.projector, 23L))
                    6 -> clientField.set(runtime, RustInferenceWorkerClient(Child()))
                }
                val observedBefore = loaded.get()
                val restored = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { continuation ->
                    restore.invoke(runtime, current, prior, f.client, owner, continuation)
                }
                assertEquals(kind == 0, restored)
                if (kind == 0) assertSame(prior, loaded.get()) else assertSame(observedBefore, loaded.get())
                f.client.closeAndJoin()
            }
        } finally {
            loaded.set(beforeLoaded); generation.set(beforeGeneration); active.set(beforeActive); clientField.set(runtime, beforeClient)
        }
    }

    @Test fun retiredWarmWitnessFallsBackToTheOriginalColdCheck() = onMain {
        val f = Fixture(); f.terminal(); f.joined()
        val profile = LocalModelCatalog.qwen35Text
        val resources = LocalDeviceResources(3000L * 1024 * 1024, false, true, 100, false, 0, true)
        assertTrue(LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT, resources, f.client.hasResidentModel(model)).accepted)
        f.client.closeAndJoin()
        assertFalse(LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT, resources, f.client.hasResidentModel(model)).accepted)
    }
}
