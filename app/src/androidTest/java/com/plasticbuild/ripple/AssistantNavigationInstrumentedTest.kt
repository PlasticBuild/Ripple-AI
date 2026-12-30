package com.plasticbuild.ripple

import android.content.Context
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.data.SnapshotStore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in real Activity/Compose wiring checks. Uses only a generated image and synthetic text.
 * Explicit online tests use real delegation/consent/search preparation with synthetic
 * search/page/helper transports. No live network or model call is made by those checks.
 * Current-turn photos require visible helper approval; prior private history is excluded.
 * No assistant-role, microphone permission, installed model or existing-history changes.
 */
@RunWith(AndroidJUnit4::class)
class AssistantNavigationInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var prefs: SharedPreferences
    private val previous = linkedMapOf<String, Any?>()
    private val preferenceRecovery = AtomicFile(File(context.cacheDir, "assistant-navigation-preference-recovery.json"))
    private var prepared = false
    private var preferenceBaseline: Map<String, Any?>? = null
    private var scenario: ActivityScenario<AssistantActivity>? = null
    private var activity: AssistantActivity? = null
    private var capture: Bitmap? = null
    private var requestId: String? = null
    private var localUrl: String? = null
    private var lumoUrl: String? = null
    private var previousSave: (suspend (Context, StoredLumoChat) -> Unit)? = null
    private var settingsPackage: String? = null
    private var lookupBrowserMonitor: Instrumentation.ActivityMonitor? = null
    private val privateMarker = "SYNTHETIC_PRIVATE_HISTORY_100"

    @Before fun prepareSyntheticOnlyEnvironment() {
        assumeTrue("Pass -e assistantNavigation true for real AssistantActivity navigation checks",
            InstrumentationRegistry.getArguments().getString("assistantNavigation") == "true")
        prefs = context.getSharedPreferences("circle_custom", 0)
        val overrides = mapOf(
            com.plasticbuild.ripple.maps.DefaultMapsApp.KEY to "",
            com.plasticbuild.ripple.maps.AiLocationSettings.KEY to false,
            AssistantPreferences.VOICE_KEY to false,
            AssistantPreferences.SPEAK_KEY to false,
            AssistantPreferences.ACTIONS_KEY to false,
            AssistantPreferences.SEARCH_KEY to "local",
            ChatRoutingSettings.LOCAL_ONLY_KEY to false,
            "engine_enabled_Local AI" to false, // Assistant must work independently of tab visibility.
            "engine_enabled_Google" to true,
            "engine_enabled_Lumo" to true,
            "snapshot_history_enabled" to false,
            "chat_history_saving" to false,
            AssistantHelpSettings.ASK_ONLINE_KEY to true,
            AssistantHelpSettings.PROVIDER_KEY to "lumo",
            // Exercise exactly the synthetic Google fixture, even when optional
            // sources have been enabled by default in a newer version.
            OnlineSource.BRAVE.key to false,
            OnlineSource.BRAVE_AI.key to false,
            OnlineSource.SEARXNG.key to false,
            OnlineSource.DUCKDUCKGO.key to false,
            OnlineSource.GOOGLE.key to true,
        )
        // Instrumentation process death skips @After. Recover an earlier run before
        // taking a new baseline, or its temporary values would become permanent.
        // Opening the real picker initializes model defaults; an explicit synthetic local
        // request also initializes its stopped flag. Restore their absence/value as well.
        val recoveryKeys = overrides.keys + setOf("local_ai_model_profile", "local_ai_automatic_model", "local_ai_stopped")
        recoverPreferences(recoveryKeys)
        preferenceBaseline = prefs.all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        recoveryKeys.forEach { previous[it] = prefs.all[it] }
        persistRecovery()
        prepared = true // @After must recover even if applying an override fails.
        val edit = prefs.edit()
        overrides.forEach { (key, value) -> when (value) {
            is Boolean -> edit.putBoolean(key, value)
            is String -> edit.putString(key, value)
        } }
        assertTrue(edit.commit())
        // Avoid retention/storage writes from closing this synthetic session.
        instrumentation.runOnMainSync {
            previousSave = LumoSupport.saveChat
            LumoSupport.saveChat = { _, _ -> }
        }
    }

    @After fun restoreOnlyTestOverrides() {
        if (!prepared) return
        try {
            scenario?.close()
            instrumentation.runOnMainSync {
                lumoUrl?.let(LumoSupport::closeSearchConversation)
                localUrl?.let(LumoSupport::closeAssistant)
                requestId?.let(AssistantLaunchCapture::close)
            }
            instrumentation.waitForIdleSync()
        } finally {
            lookupBrowserMonitor?.let(instrumentation::removeMonitor)
            instrumentation.runOnMainSync { previousSave?.let { LumoSupport.saveChat = it } }
            recoverPreferences(previous.keys)
            // The production screenshot lifecycle may still have an OCR callback holding the
            // immutable test bitmap. Drop ownership; do not recycle underneath that callback.
            capture = null
            assertPreferenceRestoration()
        }
    }

    private fun assertPreferenceRestoration() {
        val before = requireNotNull(preferenceBaseline)
        val after = prefs.all
        val changed = (before.keys + after.keys).filter { key ->
            before.containsKey(key) != after.containsKey(key) || before[key] != after[key]
        }.sorted()
        fun type(values: Map<String, *>, key: String): String = if (!values.containsKey(key)) "absent" else when (values[key]) {
            is Boolean -> "boolean"
            is String -> "string"
            is Int -> "int"
            is Long -> "long"
            is Float -> "float"
            is Set<*> -> "string-set"
            else -> "unexpected"
        }
        assertTrue("Preference diagnostic must remain bounded", changed.size <= 64 && changed.all { it.length <= 256 })
        val keys = org.json.JSONArray()
        changed.forEach { key -> keys.put(JSONObject().put("name", key).put("beforeType", type(before, key)).put("afterType", type(after, key))) }
        val report = JSONObject().put("schema", 1).put("changedKeys", keys).put("typedMapExact", changed.isEmpty())
        val raw = report.toString()
        assertTrue("Preference diagnostic must remain bounded", raw.toByteArray(Charsets.UTF_8).size <= 16_384)
        instrumentation.sendStatus(0, Bundle().apply { putString("assistantPreferenceRestoration", raw) })
        assertTrue("Existing assistant recovery left changed preference keys: ${changed.joinToString()}", changed.isEmpty())
    }

    @Test fun finalTranscriptAtReplyBoundarySubmitsOnceWithoutTyping() {
        launchAboveSettings(stageScreen = false)
        val local = requireNotNull(LumoSupport.conversation(requireNotNull(localUrl)))
        val request = "What can you do?"
        compose.runOnIdle {
            val host = requireNotNull(activity)
            ChatRoutingSettings.setLocalOnly(context, true)
            val session = field(host, "voiceSession").get(host) as AssistantVoiceSession
            session.awaitingReply(emptySet())
            val mic = field(host, "dictation").get(host)
            @Suppress("UNCHECKED_CAST")
            val onFinal = field(mic, "onText").get(mic) as (String) -> Unit
            onFinal(request)
        }
        compose.waitUntil(15_000) { onMain { !local.busy && local.messages.lastOrNull()?.role == "assistant" } }
        compose.runOnIdle {
            assertEquals(listOf(request), local.messages.filter { it.role == "user" }.map { it.text })
            assertTrue(local.draft.isBlank())
            assertTrue(local.stagedAttachments.isEmpty())
        }
    }

    @Test fun centeredAssistantHeaderAndControlsStayAboveLiveTranscript() {
        launchAboveSettings(stageScreen = false)
        compose.runOnUiThread {
            @Suppress("UNCHECKED_CAST")
            val transcript = field(requireNotNull(activity), "voiceTranscript\$delegate").get(activity) as androidx.compose.runtime.MutableState<String>
            transcript.value = "Synthetic live speech for layout"
        }
        // The collapsed-sheet header is clickable and merges descendants.
        // Measure the actual title, not the resulting full-width tab semantics.
        val title = compose.onNode(hasText("Local AI") and isSelected(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals(root.center.x.toDouble(), title.center.x.toDouble(), 8.0)
        // The current assistant selector belongs inside the bottom composer,
        // rather than beside the centered capture-sheet title.
        val picker = compose.onNodeWithTag("assistant-model-selector").assertIsDisplayed()
            .assert(hasContentDescription("choose assistant", substring = true))
            .assert(hasAnyAncestor(hasTestTag("home-model-row")))
            .assert(hasAnyAncestor(hasTestTag("chat-composer")))
        val pickerLabel = when {
            LocalFusion.enabled(context) -> "Fusion"
            LocalModelManager.automatic(context) -> "Automatic"
            else -> LocalModelManager.selectedProfile(context).title
        }
        picker.assert(hasText(pickerLabel, substring = true))
        val words = compose.onNodeWithText("Synthetic live speech for layout").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val pickerBounds = picker.fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("chat-composer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithContentDescription("Send message").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Composer picker remains below the live transcript", pickerBounds.top >= words.bottom - 2f)
        assertTrue("Picker remains within the composer's left/right edges",
            pickerBounds.left >= composer.left - 2f && pickerBounds.right <= composer.right + 2f)
        assertTrue("Picker remains inside the same composer outline",
            pickerBounds.top >= composer.top - 2f && pickerBounds.bottom <= composer.bottom + 2f)
        assertTrue("Model row remains above the input's Send control", pickerBounds.bottom <= send.top + 2f)
        listOf("Take photo", "Attach current screen", "Read reply aloud offline").forEach { label ->
            val button = compose.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$label appears before the transcript", button.bottom <= words.top)
        }
        instrumentation.uiAutomation.takeScreenshot()?.let { image ->
            File(context.getExternalFilesDir(null), "ripple123-synthetic-assistant-header.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            image.recycle()
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after header layout check")
    }

    @Test fun explicitGoogleLookupRequiresApprovalUsesOnlyNamedQueryAndCloseReturnsToSettings() {
        launchAboveSettings()
        val local = requireNotNull(localUrl).let(LumoSupport::conversation)!!
        val fixture = installSyntheticOnlineLookup(local)
        compose.onNode(hasText("Local AI") and isSelected()).assertIsDisplayed()
        compose.runOnUiThread {
            ChatRoutingSettings.setLocalOnly(context, true)
            assertEquals(ChatProvider.LOCAL, local.provider)
            assertEquals(1, local.stagedAttachments.sumOf { it.images.size })
            assertTrue(local.messages.isEmpty())
            local.messages.add(LumoMessage("user", privateMarker))
        }

        val query = "ripple synthetic hundred red panda & blue square"
        compose.onNode(hasSetTextAction()).performTextInput("search Google for $query")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(15_000) { onMain { !local.busy && local.messages.lastOrNull()?.role == "assistant" } }
        compose.runOnIdle {
            assertTrue(local.messages.last().text.contains("Nothing was sent online."))
            assertNull(local.onlineConsentPending)
            assertEquals("", local.draft)
            assertTrue(local.stagedAttachments.isEmpty())
            assertEquals(1, local.messages.last { it.role == "user" }.attachments.sumOf { it.images.size })
        }
        assertNoOnlineDispatch(fixture)
        assertNoAutomaticBrowser(fixture)
        compose.onNode(hasText("Local AI") and isSelected()).assertIsDisplayed()
        compose.onNodeWithText("SmartScan").assertDoesNotExist()
        compose.onNodeWithContentDescription("Menu").assertDoesNotExist()
        compose.onNode(hasText("Google") and hasClickAction()).assertDoesNotExist()

        // A new deliberate current-turn photo may be shared with the helper only
        // after its dialog. The earlier photo remains private prior history.
        compose.runOnUiThread { ChatRoutingSettings.setLocalOnly(context, false) }
        compose.onNodeWithContentDescription("Attach current screen").performClick()
        compose.waitUntil(15_000) { onMain { local.stagedAttachments.sumOf { it.images.size } == 1 } }
        val selectedPhoto = onMain { local.stagedAttachments.single().images.single() }
        compose.onNode(hasSetTextAction()).performTextInput("search Google for $query")
        compose.onNodeWithContentDescription("Send message").assertIsEnabled().performClick()
        awaitLookupDisclosure(local)
        assertNoOnlineDispatch(fixture)
        assertNoAutomaticBrowser(fixture)
        val submittedId = onMain { local.messages.last { it.role == "user" }.id }
        compose.onNodeWithContentDescription("Stay local").performClick()
        compose.waitUntil(15_000) { onMain { !local.busy && local.error?.contains("not approved") == true } }
        assertNoOnlineDispatch(fixture)
        compose.runOnIdle {
            assertSame(selectedPhoto, local.messages.last { it.role == "user" }.attachments.single().images.single())
            assertFalse(selectedPhoto.preview!!.isRecycled)
        }
        hideKeyboardIfOpen()
        compose.onNodeWithText("Retry", useUnmergedTree = true).performClick()
        awaitLookupDisclosure(local)
        assertNoOnlineDispatch(fixture)
        compose.onNodeWithText("Allow for this conversation").performClick()
        awaitSyntheticLookupReply(local, fixture)
        assertApprovedLookup(fixture, query, selectedPhoto, OnlineSource.GOOGLE)
        compose.runOnIdle { assertEquals(submittedId, local.messages.last { it.role == "user" }.id) }
        assertNoAutomaticBrowser(fixture)
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after approved Google source lookup")
        reportSyntheticLookup("google", fixture, query, blockedByLocalOnly = true, declineBlocked = true)
    }

    @Test fun explicitLumoLookupUsesApprovedCurrentPhotoExcludesPrivateHistoryAndBackReturnsToSettings() {
        launchAboveSettings()
        val local = requireNotNull(localUrl).let(LumoSupport::conversation)!!
        val fixture = installSyntheticOnlineLookup(local)
        val query = "synthetic red panda facts"
        val selectedPhoto = onMain { local.stagedAttachments.single().images.single() }
        compose.runOnUiThread {
            local.messages.add(LumoMessage("user", privateMarker,
                attachments = listOf(LumoAttachment("Earlier private document", text = privateMarker))))
            assertEquals(1, local.stagedAttachments.sumOf { it.images.size })
            // Invoke the real foreground handler; the completion seam replaces only
            // external transports, preserving the actual submission and consent UI.
            val submit = AssistantActivity::class.java.getDeclaredMethod("submitRequest", String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            assertEquals(true, submit.invoke(requireNotNull(activity), "search Lumo for $query", false))
        }
        awaitLookupDisclosure(local)
        assertNoOnlineDispatch(fixture)
        assertNoAutomaticBrowser(fixture)
        compose.onNodeWithText("Allow for this conversation").performClick()
        awaitSyntheticLookupReply(local, fixture)
        assertApprovedLookup(fixture, query, selectedPhoto, expectedSource = null)
        compose.runOnIdle {
            assertEquals(localUrl, property<String?>(requireNotNull(activity), "getChatUrl"))
            assertEquals(ChatProvider.LOCAL, local.provider)
            assertEquals(privateMarker, local.messages.first().text)
            assertEquals(privateMarker, local.messages.first().attachments.single().text)
            assertTrue(local.stagedAttachments.isEmpty())
            assertSame(selectedPhoto, local.messages.last { it.role == "user" }.attachments.single().images.single())
        }
        compose.onNode(hasText("Local AI") and isSelected()).assertIsDisplayed()
        assertNoAutomaticBrowser(fixture)
        hideKeyboardIfOpen()
        compose.waitForIdle()
        onMain { requireNotNull(activity).onBackPressedDispatcher.onBackPressed() }
        awaitSettingsReturn("Back after approved Lumo helper lookup")
        reportSyntheticLookup("lumo", fixture, query, blockedByLocalOnly = false, declineBlocked = false)
    }

    @Test fun pendingPhotoCanBeRemovedAndIsNotRestagedAfterRecreation() {
        launchAboveSettings()
        val url = requireNotNull(localUrl)
        compose.onNodeWithContentDescription("Remove unsent Screen selection").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(requireNotNull(LumoSupport.conversation(url)).stagedAttachments.isEmpty()) }
        scenario!!.recreate()
        scenario!!.onActivity { activity = it }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(url, property<String?>(requireNotNull(activity), "getChatUrl"))
            assertTrue(requireNotNull(LumoSupport.conversation(url)).stagedAttachments.isEmpty())
            assertTrue(requireNotNull(LumoSupport.conversation(url)).messages.isEmpty())
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after removing pending photo")
    }

    @Test fun closingThenInvokingAgainStartsFreshLocalChatWithoutPriorDraftOrMessages() {
        launchAboveSettings()
        val previousUrl = requireNotNull(localUrl)
        compose.runOnIdle {
            val previous = requireNotNull(LumoSupport.conversation(previousUrl))
            previous.messages.add(LumoMessage("user", "Synthetic previous voice question"))
            previous.messages.add(LumoMessage("assistant", "Synthetic previous answer"))
            previous.draft = "Synthetic unsent draft"
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X before a fresh system invocation")
        compose.runOnIdle { assertNull(LumoSupport.conversation(previousUrl)) }
        launchAboveSettings()
        compose.runOnIdle {
            val current = requireNotNull(LumoSupport.conversation(requireNotNull(localUrl)))
            assertNotEquals(previousUrl, localUrl)
            assertEquals(ChatProvider.LOCAL, current.provider)
            assertTrue(current.messages.isEmpty())
            assertEquals("", current.draft)
            assertEquals(1, current.stagedAttachments.size)
            assertFalse(current.busy)
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after fresh system invocation")
    }

    @Test fun newSystemInvocationWhileVisibleRetiresOldConversationAndCapture() {
        launchAboveSettings()
        val previousUrl = requireNotNull(localUrl)
        compose.runOnIdle {
            val previous = requireNotNull(LumoSupport.conversation(previousUrl))
            previous.messages.add(LumoMessage("user", "Synthetic old invocation"))
            previous.draft = "Synthetic old draft"
            requestId = AssistantLaunchCapture.begin()
            AssistantLaunchCapture.completeWithoutScreenshot(requireNotNull(requestId))
            context.startActivity(AssistantActivity.intent(context, requireNotNull(requestId)))
        }
        compose.waitUntil(15_000) { onMain {
            property<String?>(requireNotNull(activity), "getChatUrl")?.let { it != previousUrl && LumoSupport.conversation(it) != null } == true
        } }
        compose.runOnIdle {
            localUrl = property<String?>(requireNotNull(activity), "getChatUrl")
            val current = requireNotNull(localUrl?.let(LumoSupport::conversation))
            assertNull(LumoSupport.conversation(previousUrl))
            assertEquals(ChatProvider.LOCAL, current.provider)
            assertTrue(current.messages.isEmpty())
            assertTrue(current.stagedAttachments.isEmpty())
            assertEquals("", current.draft)
            assertFalse(current.busy)
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after replacement system invocation")
    }

    @Test fun assistantOffersOnlineChoiceWithoutSendingAndKeepsVoiceOptionsOutOfToolbar() {
        launchAboveSettings()
        val draft = "Synthetic unsent provider-switch draft"
        val pending = onMain {
            val local = requireNotNull(localUrl?.let(LumoSupport::conversation))
            assertTrue(local.messages.isEmpty())
            local.draft = draft
            local.stagedAttachments.toList().also { assertEquals(1, it.size) }
        }
        compose.onNodeWithText("SmartScan").assertDoesNotExist()
        compose.onNodeWithContentDescription("Menu").assertDoesNotExist()
        compose.onNodeWithContentDescription("Unmute microphone; hold to talk temporarily").assertIsDisplayed()
        compose.onNodeWithContentDescription("Assistant voice options").assertDoesNotExist()
        compose.onNode(hasContentDescription("choose assistant", substring = true)).performClick()
        compose.onNodeWithContentDescription("Local only: require manual online Send").performClick()
        compose.onNodeWithText("Lumo").performScrollTo().performClick()
        compose.waitUntil(15_000) { onMain {
            property<String?>(requireNotNull(activity), "getChatUrl")?.let(LumoSupport::conversation)?.provider == ChatProvider.LUMO
        } }
        compose.runOnIdle {
            val url = property<String?>(requireNotNull(activity), "getChatUrl")!!
            lumoUrl = url
            val online = requireNotNull(LumoSupport.conversation(url))
            assertTrue(ChatRoutingSettings.localOnly(context))
            assertTrue(online.messages.isEmpty())
            assertEquals(draft, online.draft)
            assertEquals(pending.map { it.name }, online.stagedAttachments.map { it.name })
            assertEquals(pending.flatMap { it.images }.map { it.jpeg }, online.stagedAttachments.flatMap { it.images }.map { it.jpeg })
            assertFalse(online.busy)
        }
        compose.onNodeWithText("Switch to Lumo?").assertDoesNotExist()
        compose.onNodeWithText("New chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove unsent Screen selection").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after selecting online assistant without sending")
    }

    @Test fun typingKeepsAssistantAndKeyboardOpenWithoutAutomaticallyAttachingScreen() {
        launchAboveSettings(stageScreen = false)
        val url = requireNotNull(localUrl)
        val mic = compose.onNodeWithContentDescription("Unmute microphone; hold to talk temporarily").fetchSemanticsNode().boundsInRoot
        val density = context.resources.displayMetrics.density
        assertTrue("Microphone needs an80dp target", mic.width / density >= 79f)
        val composer=compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val otherControls=compose.onNodeWithContentDescription("Take photo").fetchSemanticsNode().boundsInRoot
        assertTrue("Text bar is below microphone", composer.top >= mic.bottom)
        assertTrue("Other controls remain above chat", otherControls.bottom < mic.top)
        compose.onNode(hasSetTextAction()).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Synthetic unsent typed question")
        compose.waitUntil(10_000) { onMain { androidx.core.view.ViewCompat.getRootWindowInsets(requireNotNull(activity).window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true } }
        SystemClock.sleep(2000)
        compose.onNode(hasSetTextAction()).assertIsFocused().assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").assertIsDisplayed()
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        compose.runOnIdle {
            val chat = requireNotNull(LumoSupport.conversation(url))
            assertEquals("Synthetic unsent typed question", chat.draft)
            assertTrue(chat.messages.isEmpty()); assertTrue(chat.stagedAttachments.isEmpty())
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after real keyboard typing")
    }

    @Test fun localAiPlaceResourceShowsInlineMapAndMapsAppChooser() {
        launchAboveSettings(stageScreen = false)
        val url = requireNotNull(localUrl)
        val found = listOf(com.plasticbuild.ripple.maps.MapPlace(48.8584,2.2945,"Synthetic cafe in Paris"))
        var query = ""
        compose.runOnIdle {
            val chat=requireNotNull(LumoSupport.conversation(url))
            field(chat,"completion").set(chat, ChatCompletionBackend { _, _, _, _, _ ->
                "{\"ripple_map_search\":{\"query\":\"cafes in Paris\"}}"
            })
            val lookup: suspend (Context,String)->List<com.plasticbuild.ripple.maps.MapPlace> = { _, value -> query=value; found }
            field(chat,"placeLookup").set(chat,lookup)
        }
        compose.onNode(hasSetTextAction()).performTextInput("Which cafes would you suggest in Paris?")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(15_000) { onMain { LumoSupport.conversation(url)?.messages?.any { it.role=="assistant" && it.attachments.any { a -> a.name==com.plasticbuild.ripple.maps.AssistantPlaceLookup.RESULT_ATTACHMENT } } == true } }
        hideKeyboardIfOpen()
        compose.onNodeWithText("Synthetic cafe in Paris").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open in maps app").performScrollTo().assertIsDisplayed()
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Larger map")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Larger map").performScrollTo().performClick()
        compose.onNodeWithText("Smaller map").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("cafes in Paris",query)
            val chat=requireNotNull(LumoSupport.conversation(url))
            assertEquals(found,com.plasticbuild.ripple.maps.AssistantPlaceLookup.places(chat.messages.last().attachments.single()))
        }
        var mapReady=false
        compose.waitUntil(20_000) {
            onMain {
                mapViews(requireNotNull(activity).window.decorView).forEach { view ->
                    view.getMapAsync { map -> mapReady = map.style?.isFullyLoaded == true && map.markers.isNotEmpty() }
                }
                mapReady
            }
        }
        SystemClock.sleep(3000) // Permit native tiles to paint after style/pin readiness.
        // Synthetic content only; retain a visual witness without the source Settings screen.
        instrumentation.uiAutomation.takeScreenshot()?.let { image ->
            java.io.File(context.getExternalFilesDir(null),"ripple118-chat-map.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
            image.recycle()
        }
        compose.onNodeWithText("Open in maps app").performScrollTo().performClick()
        compose.onNodeWithText("Choose maps app").assertIsDisplayed()
        // The independent Ripple AVD does not necessarily contain the Maps
        // project's app. Exercise a real geo: handler already provisioned there.
        val installedMaps = com.plasticbuild.ripple.maps.DefaultMapsApp.installed(context)
        val requestedMapsPackage = InstrumentationRegistry.getArguments().getString("assistantMapsPackage")?.takeIf { it.isNotBlank() }
        val mapsApp = requireNotNull(if (requestedMapsPackage == null) installedMaps.firstOrNull()
            else installedMaps.firstOrNull { it.packageName == requestedMapsPackage }) {
            "Provision a geo: handler on the dedicated synthetic AVD before testing maps handoff. " +
                "Requested=${requestedMapsPackage ?: "any installed handler"}; available=${installedMaps.map { it.packageName }}"
        }
        // A handler called "Maps" shares its label with the reply's tool badge.
        // Select the actual clickable chooser row, not every text occurrence.
        val mapsChoice = "maps-app-" + mapsApp.packageName
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(mapsChoice).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        compose.onNodeWithTag(mapsChoice).performScrollTo().assertIsDisplayed().performClick()
        await(10_000,"Chosen maps app opens directly") { foregroundPackage() == mapsApp.packageName }
        assertEquals(mapsApp.packageName,com.plasticbuild.ripple.maps.DefaultMapsApp.selected(context))
        assertEquals(mapsApp.packageName,com.plasticbuild.ripple.maps.DefaultMapsApp.openIntent(context,found.single().geoUri()).`package`)
        onMain { context.getSystemService(android.app.ActivityManager::class.java).appTasks.first { it.taskInfo?.baseActivity?.className==AssistantActivity::class.java.name }.moveToFront() }
        await(10_000,"Returning from chosen maps restores assistant") {
            foregroundPackage() == context.packageName && scenario?.state == Lifecycle.State.RESUMED
        }
        // Android can report the foreground package before the resumed window
        // has attached its semantics tree. Never assume the Close node exists yet.
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription("Close").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithContentDescription("Close").performClick()
        await(12_000,"Closing after external map handoff finishes the assistant") { scenario?.state == Lifecycle.State.DESTROYED }
        assertEquals("",AssistantLaunchCapture.state.value.requestId)
    }

    @Test fun nearbyAiRequestAsksForLocationAndDecliningSendsNothing() {
        launchAboveSettings(stageScreen=false)
        val url=requireNotNull(localUrl)
        var lookups=0
        val fakeLookup: suspend (Context,String)->List<com.plasticbuild.ripple.maps.MapPlace> = { _,_ -> lookups++; emptyList() }
        compose.runOnIdle { field(requireNotNull(LumoSupport.conversation(url)),"placeLookup").set(LumoSupport.conversation(url),fakeLookup) }
        compose.onNode(hasSetTextAction()).performTextInput("find cafes near me")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.locationConsentPending==true } }
        compose.onNodeWithText("Use your location?").assertIsDisplayed()
        compose.onNodeWithText("Don't allow").performClick()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.busy==false } }
        compose.runOnIdle { assertEquals(0,lookups); assertFalse(com.plasticbuild.ripple.maps.AiLocationSettings.automatic(context)) }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after declining nearby location")
    }

    @Test fun nearestNamedBusinessRoutesToMapsInsteadOfClaimingNoGps() {
        launchAboveSettings(stageScreen = false)
        val url = requireNotNull(localUrl)
        var query = ""
        val found = listOf(com.plasticbuild.ripple.maps.MapPlace(42.36, -71.06, "Synthetic Dunkin Donuts"))
        compose.runOnIdle {
            val chat = requireNotNull(LumoSupport.conversation(url))
            field(chat, "completion").set(chat, ChatCompletionBackend { _, _, _, _, _ ->
                error("A direct nearby request must not ask the language model")
            })
            val lookup: suspend (Context, String) -> List<com.plasticbuild.ripple.maps.MapPlace> = { _, requested ->
                query = requested; found
            }
            field(chat, "placeLookup").set(chat, lookup)
        }
        compose.onNode(hasSetTextAction()).performTextInput("Can you find the nearest Dunkin donuts to me?")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.locationConsentPending == true } }
        assertEquals("No lookup before approval", "", query)
        compose.onNodeWithText("Allow once").performClick()
        compose.waitUntil(15_000) { onMain { LumoSupport.conversation(url)?.messages?.lastOrNull()?.role == "assistant" } }
        compose.runOnIdle {
            assertEquals("Dunkin donuts near me", query)
            val reply = requireNotNull(LumoSupport.conversation(url)).messages.last()
            assertEquals(listOf("Maps"), reply.tools)
            assertEquals(found, com.plasticbuild.ripple.maps.AssistantPlaceLookup.places(reply.attachments.single()))
            assertFalse(reply.text.contains("don't have a gps", ignoreCase = true))
        }
        hideKeyboardIfOpen()
        compose.onNodeWithText("Synthetic Dunkin Donuts").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open in maps app").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after nearby map card")
    }

    @Test fun nearbyLocationAllowOnceDoesNotPersistAndExplicitToggleSkipsAsking() {
        launchAboveSettings(stageScreen=false)
        val url=requireNotNull(localUrl)
        var lookups=0
        val fakeLookup: suspend(Context,String)->List<com.plasticbuild.ripple.maps.MapPlace> = { _,_ -> lookups++; emptyList() }
        compose.runOnIdle { field(requireNotNull(LumoSupport.conversation(url)),"placeLookup").set(LumoSupport.conversation(url),fakeLookup) }
        fun send() {
            compose.onNode(hasSetTextAction()).performTextInput("find cafes near me")
            compose.onNodeWithContentDescription("Send message").performClick()
        }
        send()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.locationConsentPending==true } }
        compose.onNodeWithText("Allow once").performClick()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.busy==false } }
        compose.runOnIdle { assertEquals(1,lookups); assertFalse(com.plasticbuild.ripple.maps.AiLocationSettings.automatic(context)) }
        send()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.locationConsentPending==true } }
        compose.onNodeWithText("Don't allow").performClick()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.busy==false } }
        compose.runOnIdle { com.plasticbuild.ripple.maps.AiLocationSettings.setAutomatic(context,true) }
        send()
        compose.waitUntil(10_000) { onMain { LumoSupport.conversation(url)?.busy==false && lookups==2 } }
        compose.onNodeWithText("Use your location?").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after explicit nearby location policy")
    }

    @Test fun screenQuestionStagesThenSubmitsExactlyOnceAfterComposerClears() {
        launchAboveSettings(stageScreen=false)
        val url=requireNotNull(localUrl)
        compose.runOnIdle {
            val chat=requireNotNull(LumoSupport.conversation(url))
            field(chat,"completion").set(chat,ChatCompletionBackend { _,history,_,_,_ ->
                assertEquals(1,history.last().attachments.sumOf { it.images.size })
                "Synthetic screen answer"
            })
        }
        compose.onNode(hasSetTextAction()).performTextInput("What is on my screen?")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(15_000) { onMain { LumoSupport.conversation(url)?.messages?.lastOrNull()?.text=="Synthetic screen answer" } }
        compose.runOnIdle {
            val chat=requireNotNull(LumoSupport.conversation(url))
            assertEquals(1,chat.messages.count { it.role=="user" })
            assertTrue(chat.stagedAttachments.isEmpty());assertEquals("",chat.draft)
        }
        compose.onNodeWithContentDescription("Close").performClick()
        awaitSettingsReturn("X after explicit screen question")
    }

    private data class SyntheticHelperReceipt(val invocation: AssistantHelpInvocation, val input: OnlineToolInput)
    private class SyntheticOnlineLookup {
        val searches = CopyOnWriteArrayList<Pair<OnlineSource, String>>()
        val requestedSources = CopyOnWriteArrayList<OnlineSource?>()
        val helpers = CopyOnWriteArrayList<SyntheticHelperReceipt>()
        val browserIntents = CopyOnWriteArrayList<Intent>()
        val tools = CopyOnWriteArrayList<String>()
        val reply = "Synthetic approved search answer about red pandas."
    }

    /** Only external fetch/page/helper transport is synthetic; policy and routing stay real. */
    private fun installSyntheticOnlineLookup(local: LumoConversation): SyntheticOnlineLookup {
        val fixture = SyntheticOnlineLookup()
        lookupBrowserMonitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_VIEW && intent.data?.scheme in setOf("https", "http")) {
                    fixture.browserIntents += Intent(intent)
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
                return null
            }
        }.also(instrumentation::addMonitor)
        compose.runOnIdle {
            field(local, "completion").set(local, ChatCompletionBackend { app, history, prompt, visual, update ->
                AssistantDelegation.complete(local.provider, history, prompt, visual, false,
                    AssistantHelpSettings.effectiveLocalEnabled(app), ChatRoutingSettings.automaticOnlineHelp(app, local.provider),
                    AssistantHelpSettings.onlineProvider(app), AssistantHelpBackend { invocation, _ ->
                        assertEquals("Explicit lookup must bypass native answer/decision/final generation", AssistantHelpPhase.HELPER, invocation.phase)
                        assertEquals(ChatProvider.LUMO, invocation.provider)
                        OnlineHelpConsent.requireApproval(app, invocation.provider) { helper -> local.requestOnlineConsent(helper) }
                        ChatRoutingSettings.requireAllowed(app, ProviderRegistry.resolve(app, invocation.provider.key)!!)
                        val prepared = AssistantOnlineTools.prepare(app, history, invocation,
                            authorizeLocation = { error("These synthetic facts do not require location") }, status = {},
                            toolUsed = { fixture.tools += it },
                            weather = { _, _ -> error("Unexpected weather lookup") },
                            nearby = { _, _ -> error("Unexpected nearby lookup") },
                            search = { query, preferred ->
                                fixture.requestedSources += preferred
                                OnlineSourceSearch.lookup(app, query, preferred,
                                    fetch = { source, wireQuery ->
                                        fixture.searches += source to wireQuery
                                        OnlineSourceSearch.parse(source,
                                            "<a href=\"https://example.org/ripple126-public-panda\">Synthetic public panda facts</a>")
                                    }, readPages = true,
                                    reader = { lead -> OnlinePageRead(lead.source, lead.title, lead.url,
                                        text = "Synthetic public red panda reference; no private history or photo input.") })
                            })
                        fixture.helpers += SyntheticHelperReceipt(invocation, prepared)
                        fixture.tools += invocation.provider.title
                        fixture.reply
                    }, onlinePermitted = !ChatRoutingSettings.localOnly(app),
                    currentInformationHandoff = LocalAssistantCapabilities.currentInformationHandoff(
                        LocalAssistantCapabilities.access(app, local.provider)), update = update)
            })
        }
        return fixture
    }

    private fun awaitLookupDisclosure(local: LumoConversation) {
        compose.waitUntil(15_000) { onMain { local.onlineConsentPending == ChatProvider.LUMO } }
        compose.onNodeWithText("Check online with Lumo?").assertIsDisplayed()
        compose.onNodeWithText("Your latest question and its attached photos or files will be sent to Lumo.", substring = true)
            .assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, local.messages.last { it.role == "user" }.attachments.sumOf { it.images.size }) }
    }

    private fun assertNoOnlineDispatch(fixture: SyntheticOnlineLookup) {
        assertTrue("No public query before approval, after decline, or in Local only", fixture.searches.isEmpty())
        assertTrue("No helper transport before approval, after decline, or in Local only", fixture.helpers.isEmpty())
    }

    private fun awaitSyntheticLookupReply(local: LumoConversation, fixture: SyntheticOnlineLookup) {
        compose.waitUntil(15_000) { onMain { !local.busy && local.messages.lastOrNull()?.text == fixture.reply } }
        compose.runOnIdle {
            assertNull(local.error); assertNull(local.onlineConsentPending)
            assertEquals(RequestPhase.COMPLETED, local.messages.last { it.role == "user" }.request!!.phase)
            assertTrue(AssistantHelpSettings.askBeforeOnline(context))
        }
    }

    private fun assertApprovedLookup(fixture: SyntheticOnlineLookup, query: String, photo: LumoImage,
        expectedSource: OnlineSource?) {
        val helper = fixture.helpers.single()
        assertEquals(ChatProvider.LUMO, helper.invocation.provider)
        assertEquals(AssistantHelpPhase.HELPER, helper.invocation.phase)
        assertEquals(query, helper.invocation.history.single().text)
        assertEquals(query, helper.input.history.single().text)
        assertSame(photo, helper.invocation.history.single().attachments.single().images.single())
        assertSame(photo, helper.input.history.single().attachments.single().images.single())
        assertFalse(photo.preview!!.isRecycled)
        assertTrue(helper.input.history.none { it.text.contains(privateMarker) || it.attachments.any { attachment -> attachment.text?.contains(privateMarker) == true } })
        assertFalse(helper.input.prompt.contains(privateMarker))
        assertEquals(listOf(expectedSource), fixture.requestedSources.toList())
        assertEquals(listOf(OnlineSource.GOOGLE to query), fixture.searches.toList())
        assertEquals(listOf("Google", "Lumo"), fixture.tools.toList())
        val queryUrl = OnlineSourceSearch.queryUrl(OnlineSource.GOOGLE, query)
        assertEquals(query, android.net.Uri.parse(queryUrl).getQueryParameter("q"))
        assertFalse(queryUrl.contains(privateMarker)); assertFalse(queryUrl.contains(photo.jpeg))
        if (expectedSource != null) {
            assertFalse("Named Google source disables an extra independent Lumo web search", helper.input.allowWebSearch)
            assertTrue(helper.input.prompt.contains("specifically chose Google"))
        }
    }

    private fun assertNoAutomaticBrowser(fixture: SyntheticOnlineLookup) {
        assertTrue("App-owned lookup must not launch an external browser", fixture.browserIntents.isEmpty())
        compose.runOnIdle {
            assertNull(property<AssistantSearchNavigation?>(requireNotNull(activity), "getSearchNavigation"))
            assertTrue("App-owned lookup must not create a browser pane", webViews(requireNotNull(activity).window.decorView).isEmpty())
            assertEquals(localUrl, property<String?>(requireNotNull(activity), "getChatUrl"))
        }
    }

    private fun reportSyntheticLookup(name: String, fixture: SyntheticOnlineLookup, query: String,
        blockedByLocalOnly: Boolean, declineBlocked: Boolean) {
        val helper = fixture.helpers.single()
        val report = JSONObject().put("schema", 1).put("synthetic_transports", true).put("live_network_proven", false)
            .put("requested", name).put("query", query).put("search_source", fixture.searches.single().first.title)
            .put("helper", helper.invocation.provider.title).put("helper_phase", helper.invocation.phase.name)
            .put("helper_transport_calls", fixture.helpers.size).put("public_query_calls", fixture.searches.size)
            .put("current_turn_photo_disclosed", true).put("photo_only_after_approval", true)
            .put("helper_photo_count", helper.input.history.single().attachments.sumOf { it.images.size })
            .put("prior_private_history_excluded", true).put("automatic_browser_count", fixture.browserIntents.size)
            .put("local_only_exercised_and_blocked", blockedByLocalOnly).put("decline_exercised_and_blocked", declineBlocked)
            .put("source_app_returned", settingsPackage).put("passed", true)
        val file = File(context.filesDir, "validation/ripple126-assistant-online-$name.json")
        file.parentFile!!.mkdirs(); file.writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("assistantOnlineLookup", report.toString()) })
    }

    private fun launchAboveSettings(stageScreen: Boolean = true) {
        val settings = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        settingsPackage = settings.resolveActivity(context.packageManager)?.packageName
        assertNotNull("Android Settings must be installed", settingsPackage)
        context.startActivity(settings)
        await(10_000, "Settings should be underneath the assistant") { foregroundPackage() == settingsPackage }
        capture = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply {
                drawColor(Color.WHITE)
                drawRect(36f, 88f, 200f, 252f, Paint().apply { color = Color.RED })
                drawCircle(350f, 170f, 65f, Paint().apply { color = Color.BLUE })
                drawText("SYNTHETIC PRIVATE CAPTURE 100", 16f, 45f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 23f })
            }
        }
        onMain {
            assertFalse("Synthetic captures must not enter snapshot history", SnapshotStore.enabled(context))
            assertNull("Disabled recording must return before allocating a storage job", SnapshotStore.record(context, requireNotNull(capture)))
            requestId = AssistantLaunchCapture.begin()
            assertTrue(AssistantLaunchCapture.deliver(context, requireNotNull(requestId), capture))
        }
        scenario = ActivityScenario.launch<AssistantActivity>(AssistantActivity.intent(context, requireNotNull(requestId)))
        scenario!!.onActivity { activity = it }
        compose.waitUntil(20_000) {
            onMain {
                val host = activity ?: return@onMain false
                val url = property<String?>(host, "getChatUrl")
                val conversation = url?.let(LumoSupport::conversation)
                if (conversation != null && !conversation.busy && property<Boolean>(host, "getCaptureComplete")) {
                    localUrl = url
                    true
                } else false
            }
        }
        compose.waitForIdle()
        assertEquals(Lifecycle.State.RESUMED, scenario!!.state)
        compose.runOnIdle { assertTrue(requireNotNull(localUrl?.let(LumoSupport::conversation)).stagedAttachments.isEmpty()) }
        if (stageScreen) {
            compose.onNodeWithContentDescription("Attach current screen").performClick()
            compose.waitUntil(15_000) { onMain { localUrl?.let(LumoSupport::conversation)?.stagedAttachments?.any { it.images.isNotEmpty() } == true } }
        }
    }

    private fun hideKeyboardIfOpen() {
        // Request IME dismissal directly. A queued keyboard animation from the preceding
        // Activity can otherwise consume the Back intended for the current assistant.
        onMain {
            val host=requireNotNull(activity)
            host.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(host.window.decorView.windowToken,0)
        }
        await(10_000,"IME dismissal settles without closing assistant") {
            onMain { androidx.core.view.ViewCompat.getRootWindowInsets(requireNotNull(activity).window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true }
        }
        SystemClock.sleep(500)
    }
    private fun mapViews(view: View): List<org.maplibre.android.maps.MapView> = when(view) {
        is org.maplibre.android.maps.MapView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { mapViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun awaitSettingsReturn(reason: String) {
        await(12_000, "$reason must restore Settings, not Home") {
            foregroundPackage() == settingsPackage && scenario?.state == Lifecycle.State.DESTROYED
        }
        assertEquals(Lifecycle.State.DESTROYED, scenario!!.state)
        assertEquals("", AssistantLaunchCapture.state.value.requestId)
        instrumentation.sendStatus(0, Bundle().apply { putString("assistantNavigation", "$reason: restored $settingsPackage; synthetic content only") })
    }

    private fun foregroundPackage(): String? = instrumentation.uiAutomation.rootInActiveWindow?.let { root ->
        try { root.packageName?.toString() } finally { @Suppress("DEPRECATION") root.recycle() }
    }
    private fun await(timeout: Long, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeout
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertTrue(message, condition())
    }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
    @Suppress("UNCHECKED_CAST")
    private fun <T> property(target: AssistantActivity, getter: String): T =
        AssistantActivity::class.java.getDeclaredMethod(getter).apply { isAccessible = true }.invoke(target) as T
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun webViews(view: View): List<WebView> = when (view) {
        is WebView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { webViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** Contains only the 20 overridden or initialized assistant/test keys, never unrelated preferences. */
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
