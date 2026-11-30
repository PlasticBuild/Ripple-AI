package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.AtomicFile
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real AssistantActivity callback/staging/recreation. The camera result and IO gates are synthetic.
 * No camera app launch, native OCR, model inference, network, or original decode-timing claim. */
@RunWith(AndroidJUnit4::class)
class AssistantCameraRetentionInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var prefs: SharedPreferences
    private val previous = linkedMapOf<String, Any?>()
    private val preferenceRecovery = AtomicFile(File(context.cacheDir, "assistant-camera-retention-preference-recovery.json"))
    private var prepared = false
    private var scenario: ActivityScenario<AssistantActivity>? = null
    private var activity: AssistantActivity? = null
    private var requestId: String? = null
    private val urls = linkedSetOf<String>()
    private val photos = mutableListOf<File>()
    private var previousSave: (suspend (Context, StoredLumoChat) -> Unit)? = null
    private val operationsField = ChatAttachmentOperations::class.java.getDeclaredField("operations").apply { isAccessible = true }
    private var originalOperations: Any? = null
    private var installed = false
    private val workJob = SupervisorJob()
    private val workScope = CoroutineScope(workJob + Dispatchers.Main.immediate)
    private lateinit var retained: RetainedChatAttachments
    private val holdResolution = AtomicBoolean(false)
    private val resolving = AtomicInteger()
    private val resolutionCancelled = AtomicInteger()
    private val preparing = AtomicInteger()
    private val cleaned = AtomicInteger()
    private val allowPreparation = CompletableDeferred<Unit>()

    @Before fun prepareSyntheticOnlyEnvironment() {
        assumeTrue("Exclusive-device opt-in: -e assistantNavigation true",
            InstrumentationRegistry.getArguments().getString("assistantNavigation") == "true")
        onMain {
            check(!ExternalActivityGuard.trackingVisibility && ChatAttachmentOperations.state.value.isEmpty())
            check(AssistantLaunchCapture.state.value.requestId.isEmpty()) { "An existing assistant owns the capture" }
        }
        prefs = context.getSharedPreferences("circle_custom", 0)
        val overrides = mapOf(
            AssistantPreferences.VOICE_KEY to false, AssistantPreferences.SPEAK_KEY to false,
            AssistantPreferences.ACTIONS_KEY to false, AssistantPreferences.SEARCH_KEY to "local",
            ChatRoutingSettings.LOCAL_ONLY_KEY to true,
            "engine_enabled_Local AI" to false, "engine_enabled_Google" to false,
            "engine_enabled_Lumo" to false, "snapshot_history_enabled" to false,
            "chat_history_saving" to false,
        )
        recoverPreferences(overrides.keys)
        overrides.keys.forEach { previous[it] = prefs.all[it] }
        persistRecovery()
        prepared = true
        val edit = prefs.edit()
        overrides.forEach { (key, value) -> when (value) {
            is Boolean -> edit.putBoolean(key, value)
            is String -> edit.putString(key, value)
        } }
        assertTrue(edit.commit())
        onMain {
            previousSave = LumoSupport.saveChat
            LumoSupport.saveChat = { _, _ -> }
            retained = RetainedChatAttachments(workScope,
                resolveTarget = { _, target, home ->
                    check(!home)
                    if (holdResolution.get()) {
                        resolving.incrementAndGet()
                        try { awaitCancellation() } finally { resolutionCancelled.incrementAndGet() }
                    }
                    requireNotNull(LumoSupport.conversation(target))
                },
                prepare = { app, uri, camera ->
                    check(camera)
                    preparing.incrementAndGet()
                    allowPreparation.await()
                    val bitmap = AssistantCamera.read(app, uri)
                    try { LumoAttachments.fromBitmap(bitmap, "Photo") } finally { bitmap.recycle() }
                },
                cleanupCamera = { app, uri -> AssistantCamera.delete(app, uri); cleaned.incrementAndGet() },
                finishTarget = { _, _ -> error("Assistant attachments must not finish a home target") },
                providers = MutableStateFlow(listOf(ProviderRecord("local", "Local AI", ProviderKind.LOCAL))))
            originalOperations = operationsField.get(null)
            operationsField.set(null, retained)
            installed = true
        }
    }

    @After fun restoreOnlyOwnedState() {
        if (!prepared) return
        var drained = false
        try {
            allowPreparation.complete(Unit)
            try { scenario?.close() }
            finally {
                onMain {
                    urls.forEach(LumoSupport::closeAssistant)
                    requestId?.let(AssistantLaunchCapture::close)
                    if (installed) retained.cancelAll()
                    workJob.cancel()
                }
                runBlocking { withTimeout(5_000) { workJob.join() } }
                drained = true
            }
        } finally {
            try {
                // Restore the singleton even if closing the Activity or draining a worker fails.
                onMain {
                    if (installed) operationsField.set(null, originalOperations)
                    previousSave?.let { LumoSupport.saveChat = it }
                }
            } finally {
                try { recoverPreferences(previous.keys) }
                finally {
                    // Never remove a photo underneath a worker that failed to unwind.
                    if (drained) photos.forEach { it.delete() }
                }
            }
        }
    }

    @Test fun cameraPreparationSurvivesActivityRecreationAndRemainsUnsent() {
        launchEmptyAssistant()
        val firstActivity = requireNotNull(activity)
        val target = onMain { currentUrl() }
        onMain { requireNotNull(LumoSupport.conversation(target)).draft = "Keep this synthetic unsent draft" }
        val photo = syntheticPhoto()
        onMain { deliverCameraResult(firstActivity, target, photo.first) }
        compose.waitUntil(5_000) { preparing.get() == 1 }
        compose.onNodeWithContentDescription("Take photo").assertIsNotEnabled()
        assertTrue(photo.second.exists())
        scenario!!.recreate()
        scenario!!.onActivity { activity = it }
        compose.waitUntil(5_000) { onMain { currentUrlOrNull() == target && !property<Boolean>(requireNotNull(activity), "getLoading") } }
        assertNotSame(firstActivity, activity)
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        onMain {
            assertEquals(true, retained.state.value[target]?.busy)
            val chat = requireNotNull(LumoSupport.conversation(target))
            assertTrue(chat.stagedAttachments.isEmpty()); assertTrue(chat.messages.isEmpty())
            assertEquals(0, chat.submitted)
        }
        assertTrue("Recreation must not delete a still-owned camera file", photo.second.exists())
        assertEquals(0, cleaned.get())
        compose.onNodeWithContentDescription("Take photo").assertIsNotEnabled()
        allowPreparation.complete(Unit)
        compose.waitUntil(5_000) { cleaned.get() == 1 && retained.state.value[target] == null }
        compose.onNodeWithContentDescription("Remove unsent Photo").assertIsDisplayed()
        onMain {
            val chat = requireNotNull(LumoSupport.conversation(target))
            assertEquals(1, chat.stagedAttachments.size)
            assertEquals(1, chat.stagedAttachments.single().images.size)
            assertEquals("Photo", chat.stagedAttachments.single().name)
            assertEquals("Keep this synthetic unsent draft", chat.draft)
            assertTrue(chat.messages.isEmpty()); assertEquals(0, chat.submitted); assertFalse(chat.busy)
        }
        assertFalse(photo.second.exists()); assertEquals(1, preparing.get())
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitUntil(5_000) { onMain { LumoSupport.conversation(target) == null } }
    }

    @Test fun newInvocationAndCloseCancelCameraBeforeRecipientResolution() {
        holdResolution.set(true)
        launchEmptyAssistant()
        val first = onMain { currentUrl() }
        val firstPhoto = syntheticPhoto()
        onMain { deliverCameraResult(requireNotNull(activity), first, firstPhoto.first) }
        compose.waitUntil(5_000) { resolving.get() == 1 }
        assertPreResolutionBusy(first)
        onMain {
            requestId = AssistantLaunchCapture.begin()
            AssistantLaunchCapture.completeWithoutScreenshot(requireNotNull(requestId))
            context.startActivity(AssistantActivity.intent(context, requireNotNull(requestId)))
        }
        compose.waitUntil(5_000) { onMain {
            currentUrlOrNull()?.let { it != first && !property<Boolean>(requireNotNull(activity), "getLoading") } == true
        } }
        val second = onMain { currentUrl().also { urls += it } }
        compose.waitUntil(5_000) { cleaned.get() == 1 }
        assertEquals(1, resolutionCancelled.get()); assertEquals(0, preparing.get())
        assertFalse(firstPhoto.second.exists())
        onMain { assertNull(LumoSupport.conversation(first)); assertNull(retained.state.value[first]) }
        val secondPhoto = syntheticPhoto()
        onMain { deliverCameraResult(requireNotNull(activity), second, secondPhoto.first) }
        compose.waitUntil(5_000) { resolving.get() == 2 }
        assertPreResolutionBusy(second)
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitUntil(5_000) { cleaned.get() == 2 }
        onMain { assertNull(LumoSupport.conversation(second)); assertTrue(retained.state.value.isEmpty()) }
        assertEquals(2, resolutionCancelled.get()); assertEquals(0, preparing.get())
        assertFalse(secondPhoto.second.exists())
        assertEquals("", AssistantLaunchCapture.state.value.requestId)
    }

    private fun assertPreResolutionBusy(target: String) {
        compose.onNodeWithContentDescription("Take photo").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Unmute microphone; hold to talk temporarily").assertIsNotEnabled()
        compose.onNode(hasContentDescription("choose assistant", substring = true)).assertIsNotEnabled()
        onMain {
            val chat = requireNotNull(LumoSupport.conversation(target))
            assertFalse("The resolver is gated before stageAttachment sets conversation.busy", chat.busy)
            assertEquals(true, retained.state.value[target]?.busy)
            val submit = AssistantActivity::class.java.getDeclaredMethod("submitRequest", String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            assertEquals(false, submit.invoke(requireNotNull(activity), "Synthetic request that must not send", false))
            assertEquals(0, chat.submitted); assertTrue(chat.messages.isEmpty()); assertTrue(chat.stagedAttachments.isEmpty())
        }
    }

    private fun launchEmptyAssistant() {
        onMain {
            requestId = AssistantLaunchCapture.begin()
            AssistantLaunchCapture.completeWithoutScreenshot(requireNotNull(requestId))
        }
        scenario = ActivityScenario.launch(AssistantActivity.intent(context, requireNotNull(requestId)))
        scenario!!.onActivity { activity = it }
        compose.waitUntil(15_000) { onMain {
            currentUrlOrNull()?.let { LumoSupport.conversation(it) != null && !property<Boolean>(requireNotNull(activity), "getLoading") } == true
        } }
        onMain { urls += currentUrl() }
        compose.waitForIdle()
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
    }

    /** Only this UUID file is created/deleted; do not call create(), which prunes old camera cache files. */
    private fun syntheticPhoto(): Pair<Uri, File> {
        val file = File(context.cacheDir, "assistant-camera/capture-${UUID.randomUUID()}.jpg")
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        check(file.createNewFile()); photos += file
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.BLUE)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        } finally { bitmap.recycle() }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        assertEquals(file.canonicalFile, AssistantCamera.ownFile(context, uri))
        return uri to file
    }

    /** Exercise the registered production callback without opening or pretending to test a camera app. */
    @Suppress("UNCHECKED_CAST")
    private fun deliverCameraResult(host: AssistantActivity, target: String, uri: Uri) {
        AssistantActivity::class.java.getDeclaredField("pendingCamera").apply { isAccessible = true }.set(host, uri)
        AssistantActivity::class.java.getDeclaredField("pendingCameraChat").apply { isAccessible = true }.set(host, target)
        val callbacks = ActivityResultRegistry::class.java.getDeclaredField("keyToCallback").apply { isAccessible = true }
            .get(host.activityResultRegistry) as Map<*, *>
        // The shared composer also registers TakePicture; use this Activity's exact launcher key.
        val launcher = AssistantActivity::class.java.getDeclaredField("camera").apply { isAccessible = true }
            .get(host) as ActivityResultLauncher<Uri>
        val key = launcher.javaClass.getDeclaredField("\$key").apply { isAccessible = true }.get(launcher) as String
        val camera = requireNotNull(callbacks[key]) { "The resumed assistant camera callback is not registered" }
        val contract = camera.javaClass.getDeclaredMethod("getContract").apply { isAccessible = true }.invoke(camera)
        assertTrue(contract is ActivityResultContracts.TakePicture)
        assertSame("Deliver only to the Activity camera, never the composer's separate launcher", launcher.contract, contract)
        val callback = camera.javaClass.getDeclaredMethod("getCallback").apply { isAccessible = true }.invoke(camera) as ActivityResultCallback<Boolean>
        callback.onActivityResult(true)
    }

    private fun currentUrlOrNull(): String? = activity?.let { property<String?>(it, "getChatUrl") }
    private fun currentUrl(): String = requireNotNull(currentUrlOrNull())
    @Suppress("UNCHECKED_CAST")
    private fun <T> property(target: AssistantActivity, getter: String): T =
        AssistantActivity::class.java.getDeclaredMethod(getter).apply { isAccessible = true }.invoke(target) as T
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    /** Contains only the ten overridden assistant/test keys, never unrelated preferences. */
    private fun persistRecovery() {
        val values = JSONObject()
        previous.forEach { (key, value) ->
            val entry = JSONObject()
            when (value) {
                null -> entry.put("type", "absent")
                is Boolean -> entry.put("type", "boolean").put("value", value)
                is String -> entry.put("type", "string").put("value", value)
                is Int -> entry.put("type", "int").put("value", value)
                is Long -> entry.put("type", "long").put("value", value)
                is Float -> entry.put("type", "float").put("value", value.toDouble())
                else -> throw AssertionError("Unexpected preference type for $key; no test override applied")
            }
            values.put(key, entry)
        }
        val bytes = JSONObject().put("schema", 1).put("values", values).toString().toByteArray(Charsets.UTF_8)
        assertTrue("Preference recovery record must stay small", bytes.size <= 16_384)
        val stream = preferenceRecovery.startWrite()
        try {
            stream.write(bytes)
            preferenceRecovery.finishWrite(stream) // fsync/atomic replacement before any preference mutation.
        } catch (failure: Throwable) {
            preferenceRecovery.failWrite(stream)
            throw failure
        }
        assertArrayEquals("Read back the recovery record before overriding preferences", bytes,
            preferenceRecovery.openRead().use { input ->
                assertTrue(input.channel.size() <= 16_384)
                input.readBytes()
            })
    }

    private fun recoverPreferences(allowedKeys: Set<String>) {
        if (!preferenceRecovery.baseFile.exists() && !File(preferenceRecovery.baseFile.path + ".bak").exists()) return
        val document = preferenceRecovery.openRead().use { input ->
            assertTrue("Preference recovery record is unexpectedly large; keep it for inspection", input.channel.size() <= 16_384)
            JSONObject(input.readBytes().toString(Charsets.UTF_8))
        }
        assertEquals("Unsupported test preference recovery schema", 1, document.getInt("schema"))
        val values = document.getJSONObject("values")
        assertEquals("Recovery must target exactly this test's keys", allowedKeys, values.keys().asSequence().toSet())
        val edit = prefs.edit()
        values.keys().forEach { key ->
            val entry = values.getJSONObject(key)
            when (entry.getString("type")) {
                "absent" -> edit.remove(key)
                "boolean" -> edit.putBoolean(key, entry.getBoolean("value"))
                "string" -> edit.putString(key, entry.getString("value"))
                "int" -> edit.putInt(key, entry.getInt("value"))
                "long" -> edit.putLong(key, entry.getLong("value"))
                "float" -> edit.putFloat(key, entry.getDouble("value").toFloat())
                else -> throw AssertionError("Invalid recovery type; keep the recovery file for inspection")
            }
        }
        assertTrue("Restore previous assistant preferences before deleting recovery record", edit.commit())
        preferenceRecovery.delete()
        assertFalse("Remove recovery record only after successful preference commit", preferenceRecovery.baseFile.exists())
    }
}
