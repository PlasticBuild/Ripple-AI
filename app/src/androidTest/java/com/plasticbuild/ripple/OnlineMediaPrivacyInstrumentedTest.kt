package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.os.Bundle
import android.util.Base64
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Real picked JPEG/EXIF, outbound preparation and provider JSON adapters.
 * Online transports are captured rather than contacted. Local-description tests
 * explicitly inject the on-device answer into the actual bounded sanitizer.
 * Opt in with -e onlineMediaPrivacy true on the synthetic test device.
 */
@RunWith(AndroidJUnit4::class)
class OnlineMediaPrivacyInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val prefix = "online-media-${UUID.randomUUID()}-"
    private val preferenceNames = linkedSetOf<String>()
    private val report = JSONObject().put("passed", false)
    private val protocols = JSONArray()
    private lateinit var isolated: Context
    private lateinit var temporary: File
    private lateinit var original: ByteArray
    private lateinit var selectedFile: File
    private var prepared = false
    private var scenario: ActivityScenario<out Activity>? = null
    private var chat: LumoConversation? = null
    private var assistant: AssistantActivity? = null
    private var assistantUrl: String? = null
    private var invocation: String? = null
    private val captures = CopyOnWriteArrayList<List<LumoMessage>>()
    private val originalAppPreferences = linkedMapOf<String, Any?>()

    @Before fun prepareSyntheticPhotoAndIsolatedPreferences() {
        assumeTrue("Explicit synthetic-device opt-in: -e onlineMediaPrivacy true",
            InstrumentationRegistry.getArguments().getString("onlineMediaPrivacy") == "true")
        temporary = File(app.cacheDir, prefix).apply { assertTrue(mkdirs()) }
        val syntheticModels = File(temporary, "no-backup").apply { assertTrue(mkdirs()) }
        isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = syntheticModels
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        original = instrumentation.context.assets.open("photo-privacy/orientation6.jpg").use { it.readBytes() }
        val exif = ExifInterface(ByteArrayInputStream(original))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertEquals("PRIVATE_CAMERA", exif.getAttribute(ExifInterface.TAG_MAKE))
        assertNotNull("The fixture must actually contain a GPS latitude", exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNotNull("The fixture must actually contain a GPS longitude", exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
        selectedFile = File(temporary, "PRIVATE_PERSON_LOCATION.jpg").apply { writeBytes(original) }
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("chat_history_saving", false).putBoolean("snapshot_history_enabled", false)
            .putBoolean("user_memory_enabled", false).putBoolean("local_ai_fusion", false)
            .putBoolean(BackgroundResponseSettings.KEY, false) // Synthetic ContextWrapper has no Application lifecycle.
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, false).commit()
        prepared = true
        report.put("fixtureSha256", sha256(original)).put("fixtureHasRealExifGps", true)
            .put("externalProviderContacts", 0).put("protocols", protocols)
    }

    @After fun retainEvidenceAndRemoveOnlyThisSyntheticFixture() {
        if (!prepared) return
        try {
            assertArrayEquals("The user-picked source must remain byte-for-byte intact", original, selectedFile.readBytes())
            report.put("selector", testName.methodName)
                .put("capturedOnlineCompletions", captures.size)
            if (scenario != null) instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                try { File(app.getExternalFilesDir(null), "ripple128-online-media-${testName.methodName}-ui.png")
                    .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
            }
            File(app.getExternalFilesDir(null), "ripple128-online-media-${testName.methodName}.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "ONLINE_MEDIA_PRIVACY $report\n") })
        } finally {
            scenario?.close()
            onMain {
                chat?.close()
                assistantUrl?.let(LumoSupport::closeAssistant)
                invocation?.let(AssistantLaunchCapture::close)
            }
            if (originalAppPreferences.isNotEmpty()) {
                val editor = app.getSharedPreferences("circle_custom", 0).edit()
                originalAppPreferences.forEach { (key, value) -> when (value) {
                    null -> editor.remove(key)
                    is Boolean -> editor.putBoolean(key, value)
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                } }
                assertTrue(editor.commit())
            }
            synchronized(preferenceNames) { preferenceNames.forEach { app.deleteSharedPreferences(prefix + it) } }
            check(temporary.parentFile == app.cacheDir && temporary.name == prefix)
            assertTrue(temporary.deleteRecursively())
        }
    }

    @Test fun eraseMetadataCleansRealPickedAndLegacyPhotosInEveryOnlineProviderPayload() = verified {
        val picked = pickedAttachment()
        try {
            assertCleanPhoto(Base64.decode(picked.images.single().jpeg, Base64.NO_WRAP))
            val raw = Base64.encodeToString(original, Base64.NO_WRAP)
            val history = listOf(
                LumoMessage("user", "Describe the earlier photo", listOf(LumoAttachment("PRIVATE_OLD.jpg", listOf(LumoImage(raw)))), id = "old-photo"),
                LumoMessage("assistant", "Earlier answer", id = "old-answer"),
                LumoMessage("user", "Compare the new photo", listOf(picked), id = "new-photo"))
            val prepared = runBlocking { OnlineMediaProcessing.prepare(isolated, history, "Answer the question.", OnlineMediaMode.ERASE_METADATA) }
            assertEquals(history.map { it.id }, prepared.history.map { it.id })
            assertEquals(raw, history.first().attachments.single().images.single().jpeg)
            for (kind in onlineKinds()) {
                val payload = payload(kind, prepared)
                val outgoing = imageBytes(payload)
                assertEquals("$kind must send both the past and current chosen photos", 2, outgoing.size)
                outgoing.forEach(::assertCleanPhoto)
                protocols.put(JSONObject().put("kind", kind.name).put("imageCount", outgoing.size)
                    .put("photoSha256", JSONArray(outgoing.map(::sha256))).put("metadataAbsent", true))
            }
        } finally { picked.discard() }
    }

    @Test fun localDescriptionReplacesPastAndCurrentPhotosBeforeEveryProviderAdapter() = verified {
        val picked = pickedAttachment()
        try {
            val history = listOf(
                LumoMessage("user", "Earlier photo", listOf(picked), id = "old-photo"),
                LumoMessage("assistant", "Earlier answer", id = "old-answer"),
                LumoMessage("user", "Compare this photo", listOf(picked.copy(name = "PRIVATE_CURRENT.jpg")), id = "new-photo"))
            var descriptions = 0
            val prepared = runBlocking {
                OnlineMediaProcessing.prepare(isolated, history, "Answer the question.", OnlineMediaMode.LOCAL_DESCRIPTION) { input, prompt ->
                    val sanitized = PrivacyAttachmentSanitizer().transform(input, "synthetic-local-answer-v1") {
                        descriptions++
                        PrivacyAttachmentSummary("A red area above a blue area, described locally.")
                    }
                    SnapshotContextInput(sanitized, prompt)
                }
            }
            assertTrue("Every actual source attachment must be replaced", descriptions > 0)
            assertTrue(prepared.history.all { it.attachments.isEmpty() })
            assertEquals(history.map { it.id }, prepared.history.map { it.id })
            assertTrue(history.first().attachments.single().images.isNotEmpty())
            for (kind in onlineKinds()) {
                val payload = payload(kind, prepared, vision = false)
                assertTrue("$kind must receive no image bytes", imageBytes(payload).isEmpty())
                val wire = payload.toString()
                assertTrue(wire.contains("described locally"))
                assertFalse(wire.contains("PRIVATE_"))
                assertFalse(wire.contains(picked.images.single().jpeg))
                protocols.put(JSONObject().put("kind", kind.name).put("imageCount", 0).put("localDescriptionOnly", true))
            }
            report.put("localAnswerInjected", true).put("actualBoundedSanitizerUsed", true)
        } finally { picked.discard() }
    }

    @Test fun unavailableOrInvalidLocalDescriptionFailsClosedWithoutRawPhotoFallback() = verified {
        val picked = pickedAttachment()
        try {
            val history = listOf(LumoMessage("user", "Describe this photo", listOf(picked)))
            val missingModel = runCatching { runBlocking {
                OnlineMediaProcessing.prepare(isolated, history, "Answer.", OnlineMediaMode.LOCAL_DESCRIPTION)
            } }.exceptionOrNull()
            assertTrue("The isolated empty model directory must block the request", missingModel is IOException)
            assertTrue(missingModel?.message.orEmpty().contains("not sent online", true))
            val rawFallback = runCatching { runBlocking {
                OnlineMediaProcessing.prepare(isolated, history, "Answer.", OnlineMediaMode.LOCAL_DESCRIPTION) { input, prompt ->
                    SnapshotContextInput(input, prompt)
                }
            } }.exceptionOrNull()
            assertTrue("A purported description cannot retain original attachments", rawFallback is IOException)
            assertTrue(history.single().attachments.single().images.isNotEmpty())
            assertNotEquals(LocalModelPhase.DOWNLOADING, LocalModelManager.status.value.phase)
            report.put("missingModelBlocked", true).put("rawFallbackBlocked", true)
        } finally { picked.discard() }
    }

    @Test fun requestGateRequiresConsentForPastPhotosAndReusesOnlyTheSameRequestsChoice() = verified {
        val picked = pickedAttachment()
        try {
            val history = listOf(LumoMessage("user", "Earlier photo", listOf(picked)),
                LumoMessage("assistant", "Earlier answer"), LumoMessage("user", "Explain that again"))
            OnlineMediaSettings.setMode(isolated, OnlineMediaMode.LOCAL_DESCRIPTION)
            OnlineMediaSettings.setAskEveryTime(isolated, true)
            assertTrue(OnlineMediaProcessing.hasPhotos(history))
            var approvals = 0
            val request = OnlineMediaRequest(isolated, authorize = { approvals++; OnlineMediaMode.ERASE_METADATA })
            runBlocking { repeat(2) { request.prepare(history, "Answer.") } }
            assertEquals("Primary/helper/final phases in one request share the user's choice", 1, approvals)
            assertEquals("A one-request choice must not change the remembered default", OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(isolated))
            val headless = runCatching { runBlocking { OnlineMediaRequest(isolated).prepare(history, "Answer.") } }.exceptionOrNull()
            assertTrue("Automatic/headless requests cannot hang or silently bypass Ask every time", headless is IOException)
            assertTrue(headless?.message.orEmpty().contains("cancel", true))
            var cancellations = 0
            val cancelled = runCatching { runBlocking {
                OnlineMediaRequest(isolated, authorize = { cancellations++; null }).prepare(history, "Answer.")
            } }.exceptionOrNull()
            assertTrue(cancelled is IOException)
            assertEquals(1, cancellations)
            assertTrue(history.first().attachments.single().images.isNotEmpty())
            report.put("requestApprovalCount", approvals).put("headlessBlocked", true).put("cancelledRequestBlocked", true)
        } finally { picked.discard() }
    }

    @Test fun aTextOnlyPhaseCannotPreapprovePhotosAddedToALaterOnlinePhase() = verified {
        val picked = pickedAttachment()
        try {
            OnlineMediaSettings.setMode(isolated, OnlineMediaMode.LOCAL_DESCRIPTION)
            OnlineMediaSettings.setAskEveryTime(isolated, true)
            var approvals = 0
            val request = OnlineMediaRequest(isolated, authorize = { approvals++; OnlineMediaMode.ERASE_METADATA })
            val textOnly = listOf(LumoMessage("user", "Explain this phrase"))
            runBlocking { request.prepare(textOnly, "Answer.") }
            assertEquals("Text alone needs no photo consent", 0, approvals)
            val photoPhase = runBlocking {
                request.prepare(listOf(LumoMessage("user", "Describe this photo", listOf(picked))), "Answer.")
            }
            assertEquals("The later photo phase still requires its own first media choice", 1, approvals)
            assertEquals("An explicit Erase selection must survive a remembered Local description default",
                OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(isolated))
            for (kind in onlineKinds()) {
                val outgoing = imageBytes(payload(kind, photoPhase))
                assertEquals("$kind must honor the chosen photo mode instead of resummarizing", 1, outgoing.size)
                assertCleanPhoto(outgoing.single())
            }
            report.put("textPhaseApprovalCount", 0).put("photoPhaseApprovalCount", approvals)
                .put("explicitEraseHonoredOverDescriptionDefault", true)
        } finally { picked.discard() }
    }

    @Test fun composerCancelAndDialogDismissKeepDraftPhotoAndHistoryWithoutSubmission() = verified {
        launchComposer()
        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.LOCAL_DESCRIPTION)
        OnlineMediaSettings.setAskEveryTime(isolated, true)
        stageSelectedPhoto()
        val conversation = requireNotNull(chat)
        val staged = onMain { conversation.stagedAttachments.single() }
        val draft = "Describe the colors in this photo"
        compose.onNode(hasSetTextAction()).performTextInput(draft)
        closeSoftKeyboard()
        var revokedToken: Long? = null
        for (dismissByBack in listOf(false, true)) {
            compose.onNodeWithContentDescription("Send message").performClick()
            awaitMediaConsent(conversation)
            val token = onMain { requireNotNull(conversation.mediaConsentToken) }
            revokedToken?.let { stale ->
                assertNotEquals(stale, token)
                onMain { conversation.chooseOnlineMedia(OnlineMediaMode.ERASE_METADATA, stale) }
                assertTrue("A revoked dialog cannot approve a newer prompt", onMain { conversation.mediaConsentPending })
            }
            assertUnsubmittedDraft(conversation, draft, staged)
            compose.onNodeWithTag("online-media-local_description").assertIsDisplayed()
            if (dismissByBack) pressNativeBack() else compose.onNodeWithTag("online-media-cancel").performClick()
            compose.waitUntil(5_000) { onMain { !conversation.mediaConsentPending } }
            compose.onNodeWithTag("online-media-consent").assertDoesNotExist()
            assertUnsubmittedDraft(conversation, draft, staged)
            revokedToken = token
        }
        assertTrue("Cancellation cannot prepare an online request", captures.isEmpty())
        report.put("cancelKeptDraftAndPhoto", true).put("backDismissKeptDraftAndPhoto", true)
            .put("staleApprovalRejected", true).put("noCompletionBeforeConsent", true)
    }

    @Test fun composerExplicitEraseOverridesDescriptionDefaultAndAsksAgainForEarlierPhotos() = verified {
        launchComposer()
        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.LOCAL_DESCRIPTION)
        OnlineMediaSettings.setAskEveryTime(isolated, true)
        stageSelectedPhoto()
        val conversation = requireNotNull(chat)
        for ((index, question) in listOf("Describe the colors in this photo", "Explain the earlier photo again").withIndex()) {
            compose.onNode(hasSetTextAction()).performTextInput(question)
            closeSoftKeyboard()
            compose.onNodeWithContentDescription("Send message").performClick()
            awaitMediaConsent(conversation)
            assertEquals(index, captures.size)
            compose.onNodeWithTag("online-media-local_description").assertIsDisplayed()
            compose.onNodeWithTag("online-media-erase_metadata").performClick()
            compose.waitUntil(10_000) { captures.size == index + 1 && onMain { !conversation.busy && conversation.messages.lastOrNull()?.role == "assistant" } }
            val outgoing = captures[index].flatMap { it.attachments }.flatMap { it.images }
            assertEquals("An old photo must remain subject to the new turn's choice", 1, outgoing.size)
            outgoing.forEach { assertCleanPhoto(Base64.decode(it.jpeg, Base64.NO_WRAP)) }
            assertEquals("Choosing once cannot overwrite the remembered default", OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(isolated))
            assertTrue(OnlineMediaSettings.askEveryTime(isolated))
            onMain { assertEquals(index + 1, conversation.submitted); assertEquals("", conversation.draft); assertTrue(conversation.stagedAttachments.isEmpty()) }
        }
        report.put("actualComposerSendAndConsent", true).put("pastPhotoPromptedAgain", true)
            .put("explicitEraseHonoredOverDescriptionDefault", true)
    }

    @Test fun actualAssistantSubmissionWaitsForMediaChoiceAndCancelDoesNotConsumePhoto() = verified {
        launchActualOnlineAssistant()
        val conversation = requireNotNull(chat)
        assertTrue(runBlocking { conversation.stageFile(app, selectedUri()) })
        val staged = onMain { conversation.stagedAttachments.single() }
        val question = "Describe the colors in this photo"
        onMain { conversation.draft = question }
        invokeAssistantSubmission(question)
        awaitMediaConsent(conversation)
        assertUnsubmittedDraft(conversation, question, staged)
        compose.onNodeWithTag("online-media-cancel").performClick()
        compose.waitUntil(5_000) { onMain { !conversation.mediaConsentPending } }
        assertUnsubmittedDraft(conversation, question, staged)
        invokeAssistantSubmission(question)
        awaitMediaConsent(conversation)
        compose.onNodeWithTag("online-media-erase_metadata").performClick()
        compose.waitUntil(10_000) { captures.size == 1 && onMain { !conversation.busy && conversation.messages.lastOrNull()?.role == "assistant" } }
        val images = captures.single().flatMap { it.attachments }.flatMap { it.images }
        assertEquals(1, images.size)
        images.forEach { assertCleanPhoto(Base64.decode(it.jpeg, Base64.NO_WRAP)) }
        onMain { assertEquals(1, conversation.submitted); assertTrue(conversation.stagedAttachments.isEmpty()); assertEquals("", conversation.draft) }
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
        report.put("actualAssistantActivity", true).put("typedSubmissionBoundary", true)
            .put("microphoneStarted", false).put("cancelKeptDraftAndPhoto", true)
    }

    @Test fun ghostPhotoDialogOmitsEraseAndRepromptsEarlierPhotosAfterCancelDespiteSavedAskOff() = verified {
        launchComposer(ghost = true)
        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.ERASE_METADATA)
        OnlineMediaSettings.setAskEveryTime(isolated, false)
        stageSelectedPhoto()
        val conversation = requireNotNull(chat)
        compose.onNode(hasSetTextAction()).performTextInput("Describe this private photo")
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Send message").performClick()
        repeat(2) { index ->
            awaitMediaConsent(conversation)
            compose.onNodeWithTag("online-media-erase_metadata").assertDoesNotExist()
            compose.onNodeWithTag("online-media-local_description").assertIsDisplayed()
            compose.onNodeWithText("Ghost keeps original photos on this device.", substring = true).assertIsDisplayed()
            assertTrue(captures.isEmpty())
            compose.onNodeWithTag("online-media-cancel").performClick()
            compose.waitUntil(5_000) { onMain { !conversation.busy && !conversation.mediaConsentPending } }
            onMain { assertEquals(1, conversation.messages.first().attachments.single().images.size) }
            if (index == 0) onMain { conversation.retry(explicitOnline = true) }
        }
        assertTrue(captures.isEmpty())
        assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(isolated))
        assertFalse(OnlineMediaSettings.askEveryTime(isolated))
        report.put("ghostOriginalPhotoNeverSent", true).put("ghostEraseChoiceAbsent", true)
            .put("ghostRetryRequiresNewPhotoApproval", true)
    }

    private fun launchComposer(ghost: Boolean = false) {
        val launched = ActivityScenario.launch(ComponentActivity::class.java)
        scenario = launched
        launched.onActivity { host ->
            val conversation = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LUMO,
                ghost = ghost,
                completion = captureOnlineCompletion())
            chat = conversation
            host.setContent {
                // The isolated context wraps the app to keep preferences/models
                // separate. System-result launchers still belong to the real host.
                CompositionLocalProvider(LocalContext provides isolated,
                    LocalActivityResultRegistryOwner provides host, LocalInterfaceAnimations provides false) {
                    MaterialTheme { Surface(Modifier.fillMaxSize()) {
                        LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true, conversationOverride = conversation)
                    } }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun launchActualOnlineAssistant() {
        val preferences = app.getSharedPreferences("circle_custom", 0)
        val keys = OnlineMediaSettings.keys + setOf(AssistantPreferences.VOICE_KEY, AssistantPreferences.SPEAK_KEY,
            AssistantPreferences.ACTIONS_KEY, ChatRoutingSettings.LOCAL_ONLY_KEY, "chat_history_saving",
            "snapshot_history_enabled", "user_memory_enabled", "local_ai_fusion")
        keys.forEach { originalAppPreferences[it] = preferences.all[it] }
        val editor = preferences.edit()
        (keys - OnlineMediaSettings.keys).forEach { editor.putBoolean(it, false) }
        assertTrue(editor.commit())
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        OnlineMediaSettings.setAskEveryTime(app, true)
        onMain { invocation = AssistantLaunchCapture.begin().also(AssistantLaunchCapture::completeWithoutScreenshot) }
        val launched = ActivityScenario.launch<AssistantActivity>(AssistantActivity.intent(app, requireNotNull(invocation)))
        scenario = launched
        launched.onActivity { assistant = it }
        compose.waitUntil(15_000) { onMain { currentAssistantConversation()?.let { !it.busy } == true } }
        onMain {
            AssistantActivity::class.java.getDeclaredMethod("changeProvider", AssistantProviderChoice::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(requireNotNull(assistant), AssistantProviderChoice(ChatProvider.LUMO), true, false)
        }
        compose.waitUntil(15_000) { onMain { currentAssistantConversation()?.provider == ChatProvider.LUMO } }
        onMain {
            val conversation = requireNotNull(currentAssistantConversation())
            LumoConversation::class.java.getDeclaredField("completion").apply { isAccessible = true }.set(conversation, captureOnlineCompletion())
            chat = conversation
        }
    }

    private fun currentAssistantConversation(): LumoConversation? {
        val host = assistant ?: return null
        if (!host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
        val field = AssistantActivity::class.java.getDeclaredField("chatUrl\$delegate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val url = (field.get(host) as androidx.compose.runtime.MutableState<String?>).value ?: return null
        assistantUrl = url
        return LumoSupport.conversation(url)
    }

    private fun invokeAssistantSubmission(question: String) = onMain {
        AssistantActivity::class.java.getDeclaredMethod("submitRequest", String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(requireNotNull(assistant), question, false)
    }

    private fun captureOnlineCompletion() = ChatCompletionBackend { _, history, _, _, _ ->
        captures += history.toList()
        "Synthetic provider response captured without a network connection."
    }

    private fun stageSelectedPhoto() { assertTrue(runBlocking { requireNotNull(chat).stageFile(isolated, selectedUri()) }) }
    private fun selectedUri() = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", selectedFile)
    private fun awaitMediaConsent(conversation: LumoConversation) {
        compose.waitUntil(5_000) { onMain { conversation.mediaConsentPending && conversation.mediaConsentToken != null } }
        compose.onNodeWithTag("online-media-consent").assertIsDisplayed()
    }
    /** The Compose dialog owns window focus; send real Back without selecting an Espresso root. */
    private fun pressNativeBack() {
        val downAt = SystemClock.uptimeMillis()
        assertTrue(instrumentation.uiAutomation.injectInputEvent(KeyEvent(downAt, downAt, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true))
        assertTrue(instrumentation.uiAutomation.injectInputEvent(KeyEvent(downAt, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true))
        instrumentation.waitForIdleSync()
    }
    private fun assertUnsubmittedDraft(conversation: LumoConversation, draft: String, staged: LumoAttachment) = onMain {
        assertEquals(draft, conversation.draft); assertTrue(conversation.messages.isEmpty())
        assertEquals(0, conversation.submitted); assertFalse(conversation.busy)
        assertNull(conversation.error)
        assertSame(staged, conversation.stagedAttachments.single()); assertTrue(captures.isEmpty())
    }

    private fun <T> onMain(block: () -> T): T {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private fun pickedAttachment() = runBlocking {
        LumoAttachments.read(isolated, FileProvider.getUriForFile(app, app.packageName + ".fileprovider", selectedFile))
    }

    // Website agents have WebView transports, not JSON API endpoints.
    private fun onlineKinds() = ProviderKind.entries.filter { when (it) {
        ProviderKind.LOCAL, ProviderKind.BRAVE_WEBSITE, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE -> false
        ProviderKind.LUMO, ProviderKind.CLAUDE, ProviderKind.GEMINI, ProviderKind.GROK,
        ProviderKind.OPENAI, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO -> true
    } }

    private fun payload(kind: ProviderKind, prepared: SnapshotContextInput, vision: Boolean = true): JSONObject {
        if (kind == ProviderKind.LUMO) return LumoProtocol.payload(prepared.history, systemPrompt = prepared.systemPrompt, visualSearchPrompt = false)
        val record = ProviderRecord("custom_fixture", "Synthetic provider", kind, "synthetic-model",
            if (kind == ProviderKind.OPENAI_COMPATIBLE || kind == ProviderKind.LM_STUDIO) "https://fixture.invalid/v1" else "", vision)
        return JSONObject(OnlineProviderProtocol.request(record, prepared.history, prepared.systemPrompt).bytes.toString(Charsets.UTF_8))
    }

    private fun imageBytes(value: Any?): List<ByteArray> {
        val images = mutableListOf<ByteArray>()
        fun visit(node: Any?) {
            when (node) {
                is String -> if (node.startsWith("data:image/")) images += Base64.decode(node.substringAfter(";base64,"), Base64.NO_WRAP)
                is JSONArray -> repeat(node.length()) { visit(node.get(it)) }
                is JSONObject -> {
                    val mime = node.optString("mimeType", node.optString("media_type"))
                    if (mime.startsWith("image/") && node.has("data")) images += Base64.decode(node.getString("data"), Base64.NO_WRAP)
                    node.keys().forEach { visit(node.get(it)) }
                }
            }
        }
        visit(value)
        return images
    }

    private fun assertCleanPhoto(bytes: ByteArray) {
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("PRIVATE_"))
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        for (key in listOf(ExifInterface.TAG_MAKE, ExifInterface.TAG_DATETIME, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LONGITUDE))
            assertNull("Outgoing photo retains EXIF $key", exif.getAttribute(key))
        assertArrayEquals(bytes, PhotoUploadPrivacy.scrubJpeg(bytes))
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(30, bitmap.width); assertEquals(50, bitmap.height)
            assertTrue("Orientation must be baked into the actual pixels", Color.red(bitmap.getPixel(15, 8)) > Color.blue(bitmap.getPixel(15, 8)))
            assertTrue(Color.blue(bitmap.getPixel(15, 42)) > Color.red(bitmap.getPixel(15, 42)))
        } finally { bitmap.recycle() }
    }

    private inline fun verified(block: () -> Unit) { block(); report.put("passed", true) }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
