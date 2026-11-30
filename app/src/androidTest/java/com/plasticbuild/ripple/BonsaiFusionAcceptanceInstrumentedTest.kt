package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real installed-pack checks on the task's isolated phone QA app. No online provider is used. */
@RunWith(AndroidJUnit4::class)
class BonsaiFusionAcceptanceInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var previous: Map<String, Any?>

    @Before fun prepare() = runBlocking<Unit> {
        LocalModelManager.refresh(app).join()
        val prefs = app.getSharedPreferences("circle_custom", 0)
        previous = prefs.all.toMap()
        prefs.edit()
            .putBoolean("local_ai_fusion", true)
            .remove("local_ai_fusion_preferred_profile")
            .putBoolean("local_ai_fusion_bonsai_coordinator", true)
            .putBoolean("chat_local_only", true)
            .putBoolean("chat_background_responses", false)
            .putBoolean("chat_history_saving", false)
            .commit()
    }

    @After fun restore() {
        val editor = app.getSharedPreferences("circle_custom", 0).edit().clear()
        previous.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        editor.commit()
    }

    @Test fun plainTextUsesInstalledBonsaiAndComplexUsesAlternative() = runBlocking {
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        try {
            assertTrue(chat.send("Say hello briefly."))
            withTimeout(180_000) {
                while (chat.busy) delay(100)
            }
            assertNull(chat.error)
            assertTrue(chat.messages.any { it.role == "assistant" && it.text.isNotBlank() })
            assertEquals("bonsai2_4b_q2", LocalModelManager.lastUsedModel.value?.profile?.id)

            val fallback = requireNotNull(LocalModelManager.resolveForTask(app,
                LocalModelTask.CHAT, textNeed = LocalTextRequestNeed.COMPLEX))
            assertNotEquals("bonsai2_4b_q2", fallback.profile.id)
            assertTrue(fallback.profile.id in setOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4", "max_quality", "ultra_quality"))
        } finally { chat.close() }
    }

    @Test fun unsupportedBackendsRefuseBeforeNativeLoading() = runBlocking {
        val cases = listOf(
            LocalBenchmarkSuite.Case("bonsai2_4b_q2", RustInferenceWorkerBackend.VULKAN, false),
            LocalBenchmarkSuite.Case("ultra_quality", RustInferenceWorkerBackend.CPU, false),
            LocalBenchmarkSuite.Case("ultra_quality", RustInferenceWorkerBackend.VULKAN, false),
        )
        val rows = LocalBenchmarkSuite.run(app, cases, resume = false)
        assertEquals(9, rows.size)
        assertTrue(rows.all { it.status == LocalBenchmarkSuite.Status.REFUSED.wire })
        assertTrue(rows.none { it.status == LocalBenchmarkSuite.Status.ERROR.wire })
    }

    @Test fun failedBonsaiAttemptRecoversWithOneRealAlternativeAnswer() = runBlocking {
        val used = mutableListOf<LocalModelExecution>()
        val visible = mutableListOf<String>()
        try {
            val answer = kotlinx.coroutines.withTimeout(180_000) {
                kotlinx.coroutines.withContext(LocalBenchmarkBackend(RustInferenceWorkerBackend.VULKAN)) {
                    ChatProviders.complete(ChatProvider.LOCAL, app,
                        listOf(LumoMessage("user", "Say hello briefly.")),
                        "You are a helpful offline assistant. Answer briefly.", false,
                        localModelUsed = { used += it }, update = { visible += it })
                }
            }
            assertTrue(answer.isNotBlank())
            assertTrue(visible.isNotEmpty())
            assertTrue(used.count { it.phase == LocalModelExecutionPhase.ANSWER } >= 2)
            assertEquals(LocalModelCatalog.bonsai2.modelName, used.first { it.phase == LocalModelExecutionPhase.ANSWER }.name)
            assertNotEquals(LocalModelCatalog.bonsai2.modelName, used.last { it.phase == LocalModelExecutionPhase.ANSWER }.name)
            assertNotEquals(LocalModelCatalog.bonsai2.modelName, LocalModelManager.lastUsedModel.value?.profile?.modelName)
        } catch (failure: Exception) {
            val resources = LocalDeviceResources.read(app)
            android.util.Log.e("BonsaiFusionQA", "Recovery failed; used=${used.map { "${it.phase}:${it.name}:${it.variant}" }}; " +
                "availableBytes=${resources.availableBytes}; lowMemory=${resources.lowMemory}; " +
                "battery=${resources.batteryPercent}; thermal=${resources.thermalStatus}; visibleParts=${visible.size}")
            throw failure
        }
    }

    @Test fun ultraAutomaticUsesRealQualifiedHexagonInference() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit()
            .putString("rust_inference_backend", RustInferenceWorkerBackend.AUTOMATIC.name).commit()
        val profile = LocalModelCatalog.ultraQuality
        val files = requireNotNull(LocalModelManager.installedModel(app, profile.id))
        val assets = RustInferenceModelAssets.resolve(app, files.modelPath, files.projectorPath)
        val requested = RustInferenceWorkerModel(assets.profile, files.modelPath, files.projectorPath,
            assets.originalAssets, RustInferenceWorkerBackend.AUTOMATIC)
        val concrete = LocalComputePolicy.resolve(requested, LocalModelManager.automatic(app), LocalFusion.enabled(app))
        assertEquals(RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON, concrete.backend)
        LocalVisionRuntime.release()
        val answer = withTimeout(180_000) {
            LocalVisionRuntime.generate(files.modelPath, files.projectorPath,
                "You are a helpful offline assistant. Answer briefly.",
                listOf(LocalVisionMessage("user", "Say hello.")), maxOutputTokens = 32,
                modelTask = LocalModelTask.CHAT) { }
        }
        assertTrue(answer.isNotBlank())
    }

    @Test fun automaticBonsaiUsesRealQualifiedHexagonForFirstPlainAnswer() = runBlocking {
        LocalInferencePreferences.setBackend(app, RustInferenceWorkerBackend.AUTOMATIC)
        LocalVisionRuntime.stop(app)
        val samples = mutableListOf<LocalComputeSample>()
        val answer = withTimeout(30_000) {
            kotlinx.coroutines.withContext(LocalComputeTraceScope { samples += it }) {
                ChatProviders.complete(ChatProvider.LOCAL, app,
                    listOf(LumoMessage("user", "Say hello briefly.")),
                    "You are a helpful offline assistant. Answer briefly.", false,
                    localModelUsed = { }, update = { })
            }
        }
        assertTrue(answer.isNotBlank())
        assertEquals("bonsai2_4b_q2", LocalModelManager.lastUsedModel.value?.profile?.id)
        val observed = requireNotNull(samples.lastOrNull {
            it.requested == RustInferenceWorkerBackend.AUTOMATIC
        })
        assertEquals(RustInferenceLoadedBackend.LLAMA_CPP_HEXAGON, observed.loaded)
        assertTrue(observed.finished && !observed.failed)
    }

    @Test fun circleToSearchVisionUsesInstalledBonsai() = runBlocking {
        var rejection: LocalModelAdmissionRejection? = null
        val route = LocalModelManager.resolveForTask(app, LocalModelTask.VISION, onRejected = { rejection = it })
        val resources = LocalDeviceResources.read(app)
        val installed = LocalModelManager.profiles.filter { LocalModelManager.installedModel(app, it.id) != null }.map { it.id }
        android.util.Log.i("BonsaiVisionQA", "route=${route?.profile?.id}; rejection=$rejection; " +
            "availableBytes=${resources.availableBytes}; lowMemory=${resources.lowMemory}; battery=${resources.batteryPercent}; " +
            "powerSave=${resources.powerSave}; thermal=${resources.thermalStatus}; charging=${resources.charging}; installed=$installed")
        assertEquals("bonsai2_4b_q2", route?.profile?.id)
    }

    @Test fun freshCpuAndHexagonBenchmarkProducesSameDeviceRanking() = runBlocking {
        val profiles = listOf("quality", "bonsai2_4b_q2", "lfm3_vl_2b_q4", "qwen35_2b_q4", "max_quality", "ultra_quality")
        val cases = profiles.flatMap { id ->
            LocalBenchmarkSuite.enginesFor(LocalModelCatalog.requireProfile(id)).map { backend ->
                LocalBenchmarkSuite.Case(id, backend, false)
            }
        }
        val expectedCases = profiles.sumOf { LocalBenchmarkSuite.enginesFor(LocalModelCatalog.requireProfile(it)).size }
        assertEquals(expectedCases, cases.size)
        assertTrue(cases.any { it.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON })
        // The connected-user benchmark is an explicit local request, including after a model preference
        // change has stopped the old worker. This uses the ordinary admission boundary; no native guard changes.
        LocalVisionRuntime.userRequest(app) { }
        val rows = LocalBenchmarkSuite.run(app, cases, resume = false)
        assertEquals(cases.size * 3, rows.size)
        assertTrue(rows.any { it.profileId == "bonsai2_4b_q2" && it.status == LocalBenchmarkSuite.Status.COMPLETE.wire })
        val order = LocalBenchmarkSuite.performanceOrder(app)
        assertTrue(order.isNotEmpty())
        assertTrue(order.all { it in profiles })
        assertNotEquals("bonsai2_4b_q2", order.first())
    }
}
