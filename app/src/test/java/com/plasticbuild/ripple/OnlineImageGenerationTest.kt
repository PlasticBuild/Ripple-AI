package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnlineImageGenerationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val originalSecrets = ProviderRegistry.secrets
    private val keys = mutableMapOf<String, String>()
    private var credentialReads = 0
    @Before fun setup() = runBlocking {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ProviderRegistry.secrets = object : ProviderSecretStore {
            override fun write(context: Context, id: String, secret: String) { keys[id] = secret }
            override fun read(context: Context, id: String): String? { credentialReads++; return keys[id] }
            override fun delete(context: Context, id: String) { keys.remove(id) }
        }
        ProviderRegistry.refresh(app)
    }
    @After fun cleanup() = runBlocking {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        ProviderRegistry.secrets = originalSecrets
        ProviderRegistry.refresh(app)
    }
    private fun record(kind: ProviderKind, endpoint: String = "") = ProviderRecord("custom_images", "Image API", kind,
        "ordinary-chat-model", ProviderRegistry.endpoint(kind, endpoint))
    private fun png(): String {
        val image = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try { image.compress(Bitmap.CompressFormat.PNG, 100, output) } finally { image.recycle() }
        return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }
    private fun response(data: String) = """{"data":[{"b64_json":"$data"}]}"""
    private suspend fun selected(): ProviderRecord {
        val item = ProviderRegistry.addOnline(app, "My images", ProviderKind.OPENAI, "chat-model", "private-test-key")
        ImageGenerationSettings.set(app, item.id, "exact-image-model")
        return item
    }
    private fun recycle(items: List<LumoAttachment>) { items.flatMap { it.images }.forEach { it.preview?.recycle() } }

    @Test fun requestUsesTheSeparateExactModelAndSavedEndpointWithNoHistoryOrPhotoFields() {
        val openai = OnlineImageGeneration.request(record(ProviderKind.OPENAI), "exact-image-model", "A red panda")
        assertEquals("https://api.openai.com/v1/images/generations", openai.url)
        val json = JSONObject(openai.bytes.toString(Charsets.UTF_8))
        assertEquals(setOf("model", "prompt", "n"), json.keys().asSequence().toSet())
        assertEquals("exact-image-model", json.getString("model")); assertEquals(1, json.getInt("n"))
        val custom = OnlineImageGeneration.request(record(ProviderKind.OPENAI_COMPATIBLE, "https://api.example.org/v1"), "my-model", "One image")
        assertEquals("https://api.example.org/v1/images/generations", custom.url)
        assertEquals("b64_json", JSONObject(custom.bytes.toString(Charsets.UTF_8)).getString("response_format"))
        val grok = OnlineImageGeneration.request(record(ProviderKind.GROK), "grok-image-model", "One image")
        assertEquals("b64_json", JSONObject(grok.bytes.toString(Charsets.UTF_8)).getString("response_format"))
    }
    @Test fun geminiUsesNativeImageModalitiesAndOneCurrentTextPrompt() {
        val request = OnlineImageGeneration.request(record(ProviderKind.GEMINI), "models/my-image-model", "A red panda")
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/my-image-model:generateContent", request.url)
        val json = JSONObject(request.bytes.toString(Charsets.UTF_8))
        assertEquals(setOf("contents", "generationConfig"), json.keys().asSequence().toSet())
        val parts = json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals(1, parts.length()); assertEquals("A red panda", parts.getJSONObject(0).getString("text"))
        assertEquals("[\"TEXT\",\"IMAGE\"]", json.getJSONObject("generationConfig").getJSONArray("responseModalities").toString())
    }
    @Test fun parserRejectsTextUrlsIncompleteOrThoughtOnlyResponses() {
        assertTrue(runCatching { OnlineImageGeneration.parse(ProviderKind.OPENAI, """{"data":[{"url":"https://example.org/image.png"}]}""") }.isFailure)
        assertTrue(runCatching { OnlineImageGeneration.parse(ProviderKind.GEMINI,
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Pretend image"}]}}]}""") }.isFailure)
        assertTrue(runCatching { OnlineImageGeneration.parse(ProviderKind.GEMINI,
            """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"AAAA"}}]}}]}""") }.isFailure)
        assertTrue(runCatching { OnlineImageGeneration.parse(ProviderKind.GEMINI,
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"thought":true,"inlineData":{"mimeType":"image/png","data":"AAAA"}}]}}]}""") }.isFailure)
        val gemini = OnlineImageGeneration.parse(ProviderKind.GEMINI,
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Caption"},{"inlineData":{"mimeType":"image/png","data":"AAAA"}}]}}]}""")
        assertEquals("AAAA", gemini.single().data)
    }
    @Test fun responseAndBase64LimitsRejectInvalidDataWithoutReturningPartialBytes() {
        assertArrayEquals(byteArrayOf(0, 0, 0), OnlineImageGeneration.decode("AAAA"))
        for (invalid in listOf("A", "AAAA=", "AA=A", "A==A", "AB==", "AAAA\n")) assertTrue(invalid,
            runCatching { OnlineImageGeneration.decode(invalid) }.isFailure)
        assertTrue(runCatching { OnlineImageGeneration.parse(ProviderKind.OPENAI, """{"data":[{"b64_json":"AAAA"},{"b64_json":"AAAA"}]}""") }.isFailure)
        val tooLarge = ByteArray(OnlineImageGeneration.MAX_RESPONSE_BYTES + 1)
        assertTrue(runCatching { OnlineImageGeneration.bounded(ByteArrayInputStream(tooLarge)) }.isFailure)
    }
    @Test fun localOnlyOrRevokedPermissionCannotReadCredentialsOrReachTheApi() = runBlocking {
        val item = selected()
        ChatRoutingSettings.setLocalOnly(app, true)
        val local = runCatching { OnlineImageGeneration.execute(app, item.provider, "One image", post = { _, _, _, _ -> fail("Local only sent"); "" }) }.exceptionOrNull()
        assertTrue(local is IOException); assertEquals(0, credentialReads)
        ChatRoutingSettings.setLocalOnly(app, false)
        val denied = runCatching { OnlineImageGeneration.execute(app, item.provider, "One image", allowed = { false }, post = { _, _, _, _ -> fail("Revoked sent"); "" }) }.exceptionOrNull()
        assertTrue(denied is CancellationException); assertEquals(0, credentialReads)
    }
    @Test fun inlineRealRasterBecomesOwnedExportableAttachmentAndApiTextNeverBecomesAnImage() = runBlocking {
        val item = selected()
        val output = OnlineImageGeneration.execute(app, item.provider, "One red panda", post = { target, key, request, allowed ->
            assertEquals(item.id, target.id); assertEquals("private-test-key", key); assertTrue(allowed())
            assertEquals("exact-image-model", JSONObject(request.bytes.toString(Charsets.UTF_8)).getString("model"))
            response(png())
        })
        try { assertEquals(1, output.size); assertEquals(1, output.single().images.size); assertNotNull(output.single().document); assertNull(output.single().text) }
        finally { recycle(output) }
        val failure = runCatching { OnlineImageGeneration.execute(app, item.provider, "One red panda", post = { _, _, _, _ ->
            """{"error":{"message":"private-test-key secret echoed"}}"""
        }) }.exceptionOrNull()
        assertNotNull(failure); assertFalse(failure!!.message.orEmpty().contains("private-test-key"))
    }
    @Test fun providerRemovalSettingsChangeAndCancellationDiscardLateGeneration() = runBlocking {
        val item = selected()
        val revoked = runCatching { OnlineImageGeneration.execute(app, item.provider, "One image", post = { _, _, _, _ ->
            ImageGenerationSettings.set(app, "lumo", ""); response(png())
        }) }.exceptionOrNull()
        assertTrue(revoked is CancellationException)
        ImageGenerationSettings.set(app, item.id, "exact-image-model")
        val removed = runCatching { OnlineImageGeneration.execute(app, item.provider, "One image", post = { _, _, _, _ ->
            ProviderRegistry.remove(app, item.id); response(png())
        }) }.exceptionOrNull()
        assertTrue(removed is CancellationException)
        val replacement = selected()
        val ready = CompletableDeferred<Unit>()
        val task = async { OnlineImageGeneration.execute(app, replacement.provider, "One image", post = { _, _, _, _ -> ready.complete(Unit); awaitCancellation() }) }
        ready.await(); task.cancelAndJoin(); assertTrue(task.isCancelled)
    }
}
