package com.plasticbuild.ripple

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OptionalTextModelCatalogTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val packs get() = OptionalTextModelCatalog.profiles
    private fun resources(bytes: Long?) = LocalDeviceResources(bytes, false, true, 100, false, 0, true)
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun exactWeightsHaveStableRevisionUrlsAndIndependentDiskIdentity() {
        assertEquals(27, packs.size)
        assertEquals(27, packs.map { it.id }.toSet().size)
        assertEquals(LocalModelCatalog.profiles.size, LocalModelCatalog.profiles.map { it.directoryName }.toSet().size)
        packs.forEach { pack ->
            val file = pack.files.single()
            assertTrue(pack.revision.matches(Regex("[0-9a-f]{40}")))
            assertTrue(file.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(file.size > 0)
            assertTrue(file.url.contains("/resolve/${pack.revision}/"))
            assertTrue(file.url.endsWith("/${file.name}"))
            assertFalse(file.url.contains("/resolve/main/"))
            assertFalse(pack.supportsImages)
            assertFalse(pack.automaticEligible)
            assertTrue(pack.optionalLarge)
        }
        assertEquals("tinyllama-1.1b-chat-v1.0.Q8_0.gguf", packs.single { it.id.contains("tinyllama") }.files.single().name)
        assertTrue(packs.single { it.id.contains("tinyllama") }.title.contains("Q8_0"))
        assertTrue(packs.single { it.id == "text_llama2_7b_q4" }.summary.contains("base completion"))
    }

    @Test fun hiddenOptionalPacksNeverLeakThroughSavedSelectionOrStartDownloads() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        OptionalModelSettings.setEnabled(app, false)
        packs.forEach { pack ->
            prefs.edit().putString("local_ai_model_profile", pack.id).commit()
            val before = prefs.all.toMap()
            assertFalse(OptionalModelSettings.profiles(app, pack.id).any { it.id == pack.id })
            assertEquals(before, prefs.all)
            assertFalse(LocalModelManager.storageDirectory(app, pack).exists())
        }
        OptionalModelSettings.setEnabled(app, true)
        // Build 60 item 9: these text-only packs are retired from ordinary choices but stay recognized so files can be removed.
        val shown = OptionalModelSettings.profiles(app).map { it.id }.toSet()
        packs.forEach { assertFalse(it.id in shown); assertTrue(LocalModelCatalog.profiles.contains(it)) }
        packs.forEach { assertFalse(LocalModelManager.storageDirectory(app, it).exists()) }
    }

    @Test fun optionalOnlyInstallationCannotPretendAutomaticOrFusionReady() {
        val ids = packs.map { it.id }.toSet()
        val ready = LocalModelReadiness(ids)
        assertFalse(ready.usable("automatic", false))
        assertFalse(ready.usable("automatic", true))
        assertNull(LocalFusionPolicy.choose(ids, LocalModelTask.CHAT, resources(Long.MAX_VALUE)))
        assertEquals(setOf("quality", "bonsai2_4b_q2"), LocalModelCatalog.requiredFusionIds)
    }

    @Test fun everyTextPackRequiresKnownFreeMemoryAndRejectsPhotoTasks() {
        packs.forEach { pack ->
            val minimum = requireNotNull(pack.minimumMemoryMiB) * 1024L * 1024L
            assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(null)))
            assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(minimum - 1)))
            assertTrue(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(minimum)))
            assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.VISION, resources(Long.MAX_VALUE)))
        }
    }

    @Test fun textWireModesRoundTripAndVulkanFollowsTheAdmittedTextProfiles() {
        val old = listOf("balanced", "quality", "high_quality", "max_quality", "ultra_quality", "qwen35_text")
        assertEquals(old, RustInferenceWorkerProfile.entries.take(6).map { it.id })
        fun reject(request: RustInferenceWorkerRequest) {
            try { RustInferenceWorkerProtocol.encode(request); fail("Invalid text request was admitted") }
            catch (_: IllegalArgumentException) { }
        }
        packs.forEach { pack ->
            val profile = RustInferenceWorkerProfile.forCatalogId(pack.id)
            assertFalse(profile.supportsImages)
            val request = RustInferenceWorkerRequest(profile, "/models/model.gguf", "", "/models", "system",
                listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "literal <s>")), maxOutputTokens = 32)
            assertEquals(request, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(request)))
            reject(request.copy(projector = "/models/projector.gguf"))
            val vulkan = request.copy(backend = RustInferenceWorkerBackend.VULKAN)
            if (profile.supportsVulkan) assertEquals(vulkan, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(vulkan)))
            else reject(vulkan)
            reject(request.copy(messages = listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "photo",
                listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(0, 0, 0)))))))
        }
    }
}
