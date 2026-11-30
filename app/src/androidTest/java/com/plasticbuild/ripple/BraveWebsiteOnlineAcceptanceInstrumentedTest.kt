package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TestName
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Explicit online emulator acceptance. No injected transport, real website/DOM, synthetic new chat only. */
@RunWith(AndroidJUnit4::class)
class BraveWebsiteOnlineAcceptanceInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val testName = TestName()
    private val prefix = "brave-online-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val sessions = mutableListOf<String>()
    private var owner: LumoConversation? = null
    // A separate image-only owner lets the accepted text cases keep their exact fixture and oracles.
    private var captureOwner by mutableStateOf<LumoConversation?>(null)
    private var ownedRoot: File? = null
    private lateinit var isolated: Context
    private var syntheticDomWitness = false
    private var textFormVariant = false
    private var noPageRetryVariant = false
    private var catalogLongFormVariant = false
    private val catalogToolHistoryNote = "A local tool may be useful in a future request. No tool has been requested or run for this shelf plan."
    private val textFormAttempts = java.util.IdentityHashMap<BraveWebsiteBroker.Request, SyntheticBraveTextFormAttempt>()
    private var diagnosticsOwned = false
    private var originalDiagnosticPrefs: Map<String, Boolean?> = emptyMap()
    private val diagnosticKeys = listOf("debug_diagnostics_enabled", "debug_diagnostics_recording")

    @Before fun admitSyntheticOnlineEmulatorOnly() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Online Brave acceptance is disabled unless explicitly selected by its host runner",
            args.getString("rippleBraveWebsiteOnlineAcceptance") == "true")
        assertEquals("com.plasticbuild.ripple", instrumentation.targetContext.packageName)
        val qemu = instrumentation.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
            .use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { reader -> reader.readText().trim() } }
        assertEquals("Never send this test from a physical/user phone", "1", qemu)
        textFormVariant = args.getString("rippleBraveTextForm") == "true"
        noPageRetryVariant = args.getString("rippleBraveNoPageRetry") == "true"
        catalogLongFormVariant = args.getString("rippleBraveCatalogLongForm") == "true"
        if (catalogLongFormVariant) {
            assertFalse("Production form validation must mount the actual production host", textFormVariant)
            assertEquals("syntheticMixedHistoryQ4UsesExactRoundDomWitness", testName.methodName)
            for (key in listOf("rippleBraveDomWitness", "rippleBraveClosedDiagnostics", "rippleBraveUtilitiesOn", "rippleBraveNoPageRetry"))
                assertEquals("Production long-form witness requires its exact independent opt-ins", "true", args.getString(key))
        }
        if (textFormVariant) assertTrue("Text-form comparison requires its separate no-page-retry control", noPageRetryVariant)
        if (textFormVariant || noPageRetryVariant) {
            assertEquals("syntheticMixedHistoryQ4UsesExactRoundDomWitness", testName.methodName)
            for (key in listOf("rippleBraveDomWitness", "rippleBraveClosedDiagnostics", "rippleBraveUtilitiesOn"))
                assertEquals("Controlled witness requires its exact independent opt-ins", "true", args.getString(key))
        }
        assertEquals(true, DeviceConnectivity.read(instrumentation.targetContext).internet)
        val host = compose.activity
        val root = File(host.cacheDir.canonicalFile, prefix + "files")
        assertFalse(root.exists()); assertTrue(root.mkdir()); assertEquals(root.absoluteFile, root.canonicalFile)
        ownedRoot = root
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        // This UUID-scoped ContextWrapper intentionally is not an Application.
        // The online bridge is tested in a real foreground Activity, not through background service admission.
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("chat_history_saving", false).putBoolean(BackgroundResponseSettings.KEY, false).apply {
                if (noPageRetryVariant) putBoolean(BrowserPrivacySettings.RETRY_KEY, false)
            }.commit())
        if (noPageRetryVariant) assertFalse("Controlled comparison cannot reload through automatic browser recovery", BrowserPrivacySettings.automaticAdBlockRetry(isolated))
        assertFalse(BackgroundResponseSettings.enabled(isolated))
        if (args.getString("rippleBraveClosedDiagnostics") == "true") beginClosedDiagnostics()
        compose.runOnUiThread {
            owner = LumoConversation(isolated, null, null, homeChat = true,
                provider = ChatProvider.BRAVE, initiallyNoLearning = true)
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    Box(Modifier.fillMaxSize()) {
                        if (textFormVariant) SyntheticBraveTextFormHost(requireNotNull(owner).braveWebsite,
                            attemptFor = { request -> textFormAttempts.getOrPut(request) { SyntheticBraveTextFormAttempt(request) } },
                            report = ::recordSyntheticTextFormAttempt, priorRound = ::recordSyntheticTextFormPriorRound)
                        LumoChatContent("synthetic-brave-online", Modifier.fillMaxSize(), onSelectScreen = null,
                            home = true, conversationOverride = requireNotNull(captureOwner ?: owner), keepHomeHeader = true,
                            hostBraveWebsite = !textFormVariant)
                    }
                }
            }
        }
    }

    @After fun retireSyntheticOwner() {
        try {
        owner?.let { chat -> compose.runOnUiThread { chat.close() } }
        compose.waitForIdle()
        textFormAttempts.clear()
        sessions.forEach { assertFalse("Completed/closed website request must retire its temporary profile capability", BrowserPrivacy.isSessionActive(it)) }
        synchronized(names) { names.toList() }.forEach { assertTrue(compose.activity.deleteSharedPreferences(prefix + it)) }
        ownedRoot?.let { root ->
            assertEquals(root.absoluteFile, root.canonicalFile)
            assertTrue("No saved chat, provider, memory or user files may be created by the synthetic chat", root.listFiles().orEmpty().isEmpty())
            assertTrue(root.delete())
        }
        } finally { finishClosedDiagnostics() }
    }

    /** Additional exact opt-in, using existing DevDebug APIs; never reset privacy ownership. */
    private fun beginClosedDiagnostics() {
        val witnessOptIn = InstrumentationRegistry.getArguments().getString("rippleBraveDomWitness") == "true"
        assertTrue("Diagnostics are limited to the exact opted-in synthetic methods",
            testName.methodName == "noAskOrdinaryChatCarriesActiveContextAcrossThreeWebsiteTurns" ||
                witnessOptIn && testName.methodName == "syntheticMixedHistoryQ4UsesExactRoundDomWitness")
        val app = compose.activity.application
        val prefs = app.getSharedPreferences("circle_custom", 0)
        originalDiagnosticPrefs = diagnosticKeys.associateWith { key ->
            if (prefs.contains(key)) prefs.getBoolean(key, false) else null
        }
        assertFalse("Do not replace an existing opted-in journal", originalDiagnosticPrefs[diagnosticKeys[0]] == true)
        val folder = File(app.noBackupFilesDir, "diagnostics")
        for (suffix in listOf("", ".bak", ".new"))
            assertFalse("Do not erase a pre-existing diagnostic journal", File(folder, "events-v1.bin$suffix").exists())
        assertTrue("Do not retire a pre-existing shared diagnostic report",
            File(app.cacheDir, "diagnostics").listFiles().orEmpty().none { it.name.startsWith("report") })
        DebugDiagnostics.initialize(app)
        assertFalse(DebugDiagnostics.status.value.enabled)
        assertFalse("An active private owner must remain protected", DebugDiagnostics.status.value.privateBlocked)
        diagnosticsOwned = true
        DebugDiagnostics.setEnabled(app, true)
        assertTrue("The real Application must own the diagnostic preference", prefs.getBoolean(diagnosticKeys[0], false))
        assertTrue(prefs.getBoolean(diagnosticKeys[1], false))
        assertTrue(DebugDiagnostics.status.value.enabled && DebugDiagnostics.status.value.recording)
        assertFalse(DebugDiagnostics.status.value.privateBlocked)
    }

    private fun finishClosedDiagnostics() {
        if (!diagnosticsOwned) return
        val app = compose.activity.application
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            val preview = requireNotNull(DebugDiagnostics.preview(app, "")) { "Closed diagnostics unavailable" }
            // Export only these four typed fields, never the report description or any free-form content.
            val pattern = Regex("^n=(\\d+) session=(\\d+) elapsedMs=(\\d+) event=(BRAVE_[A-Z_]+) result=NONE model=NONE requestedBackend=NONE durationMs=-1 inferenceSequence=-1 loadedBackend=NONE promptTokens=-1 outputTokens=-1 requestedOutputTokens=-1$")
            val allowed = DiagnosticEvent.entries.filter { it.name.startsWith("BRAVE_") }.map { it.name }.toSet()
            val rows = org.json.JSONArray()
            preview.text.lineSequence().forEach { line ->
                val found = pattern.matchEntire(line) ?: return@forEach
                val event = found.groupValues[4]
                require(event in allowed && rows.length() < DiagnosticJournal.MAX_EVENTS)
                rows.put(org.json.JSONObject().put("sequence", found.groupValues[1].toInt())
                    .put("session", found.groupValues[2].toInt()).put("elapsedMs", found.groupValues[3].toLong())
                    .put("event", event))
            }
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("rippleBraveClosedCheckpoints", rows.toString())
                putString("rippleBraveClosedScope", "Closed enum checkpoints only; explicit synthetic emulator opt-in; non-Ghost chat; no DOM, prompt, URL, image, account, or free-text diagnostic capture")
            })
        } finally {
            try {
                DebugDiagnostics.setEnabled(app, false)
                DebugDiagnostics.awaitDiskForTest()
                assertFalse(DebugDiagnostics.status.value.enabled)
                assertEquals(0, DebugDiagnostics.status.value.events)
                val folder = File(app.noBackupFilesDir, "diagnostics")
                for (suffix in listOf("", ".bak", ".new")) assertFalse(File(folder, "events-v1.bin$suffix").exists())
            } finally {
                val prefs = app.getSharedPreferences("circle_custom", 0)
                assertTrue(prefs.edit().apply {
                    originalDiagnosticPrefs.forEach { (key, value) -> if (value == null) remove(key) else putBoolean(key, value) }
                }.commit())
                originalDiagnosticPrefs.forEach { (key, value) ->
                    assertEquals(value != null, prefs.contains(key))
                    if (value != null) assertEquals(value, prefs.getBoolean(key, !value))
                }
                diagnosticsOwned = false
            }
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putBoolean("rippleBraveClosedCleanup", true)
                putBoolean("rippleBraveClosedPreferenceRestore", true)
            })
        }
    }

    private fun approveAndAwait(question: String, includeSyntheticHistory: Boolean): String {
        val chat = requireNotNull(owner)
        compose.runOnUiThread { assertTrue(chat.send(question)) }
        compose.waitUntil(15_000) { chat.braveWebsite.pending != null || !chat.busy }
        lateinit var request: BraveWebsiteBroker.Request
        compose.runOnIdle {
            assertNull(chat.error)
            request = requireNotNull(chat.braveWebsite.pending)
            assertEquals(question, request.query); assertNull(request.prompt); assertNull(request.sessionId)
        }
        compose.onNodeWithText("Send to Ask Brave website?").assertIsDisplayed()
        if (includeSyntheticHistory) {
            compose.onNode(isToggleable()).assertIsOff().performClick().assertIsOn()
            compose.runOnIdle {
                assertTrue(chat.braveWebsite.preview(request, true).contains(FIRST_QUESTION))
                assertFalse(chat.braveWebsite.preview(request, false).contains(FIRST_QUESTION))
            }
        }
        var approvedSession: String? = null
        compose.onNodeWithText("Send shown text").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { click ->
            assertTrue(click())
            assertNull(request.error)
            val session = requireNotNull(request.sessionId)
            // Check approval synchronously: a completed/canceled turn retires its profile before a later idle check.
            assertTrue(BrowserPrivacy.isSessionActive(session))
            assertTrue(BrowserPrivacy.isGhostSession(session))
            approvedSession = session; sessions += session
        }
        compose.waitUntil(5_000) { request.sessionId != null || request.error != null }
        compose.runOnIdle {
            assertNull(request.error)
            assertNull("Website turn failed before the approval idle check", chat.error)
            assertEquals(approvedSession, request.sessionId)
        }
        // Reader90s and broker120s are unchanged. A provider refusal/DOM change is a retained failure, not a retry.
        compose.waitUntil(130_000) { !chat.busy }
        var answer = ""
        compose.runOnIdle {
            assertNull(chat.error); assertNull(chat.braveWebsite.pending)
            assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            val reply = chat.messages.last()
            assertEquals("assistant", reply.role)
            assertTrue(reply.text.isNotBlank()); assertFalse(reply.text.contains("ripple_tool"))
            assertFalse(reply.text.contains("<html", ignoreCase = true))
            val decoded = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(reply.text.toByteArray(Charsets.UTF_8))).toString()
            assertEquals(reply.text, decoded)
            answer = reply.text.substringBefore("\n\nSources from Ask Brave:")
        }
        return answer
    }

    @Test fun publicQuestionThenExplicitCurrentChatContextReturnsToNativeTranscript() {
        val first = approveAndAwait(FIRST_QUESTION, false)
        assertTrue("Predeclared public-fact oracle: Paris", Regex("\\bParis\\b", RegexOption.IGNORE_CASE).containsMatchIn(first))
        val second = approveAndAwait("Which country did I just ask about? Answer with that country only.", true)
        assertTrue("Predeclared contextual oracle: France", Regex("\\bFrance\\b", RegexOption.IGNORE_CASE).containsMatchIn(second))
        compose.runOnIdle {
            assertEquals(2, requireNotNull(owner).submitted)
            assertEquals(2, requireNotNull(owner).messages.count { it.role == "user" })
            assertEquals(2, sessions.distinct().size)
        }
    }
    @Test fun warOf1812FromRippleComposerReturnsAnAnswerWithoutSecondConsent() {
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, false).commit()
        compose.onNode(hasSetTextAction()).performTextInput("Tell me about the war of 1812.")
        compose.onNodeWithContentDescription("Send message").performClick()
        val chat = requireNotNull(owner)
        compose.waitUntil(15_000) { chat.braveWebsite.pending != null || !chat.busy }
        compose.onNodeWithText("Send to Ask Brave website?").assertDoesNotExist()
        compose.waitUntil(130_000) { !chat.busy }
        compose.runOnIdle {
            assertNull("The in-app website bridge must complete", chat.error)
            val answer = chat.messages.last().also { assertEquals("assistant", it.role) }.text
            assertTrue("Expected a substantive history answer, not a search-plan placeholder: $answer",
                answer.length > 180 && answer.contains("1812") &&
                    Regex("Britain|British|United States|American", RegexOption.IGNORE_CASE).containsMatchIn(answer))
            assertFalse("Intermediate search narration must not be the whole answer",
                Regex("(?is)^.{0,80}search results.{0,80}let me search.{0,80}$").matches(answer.trim()))
            val result = android.os.Bundle().apply {
                putString("rippleBrave1812Answer", answer.take(6000))
                putString("rippleBrave1812Scope", "Actual Ripple composer/conversation/public website DOM; isolated synthetic emulator chat; no injected completion")
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, result)
        }
        compose.onNodeWithTag("chat-message-${chat.messages.last().id}", useUnmergedTree = true).assertExists()
    }
    /** One composer turn under no-ask: observe the auto-approved request while live, then the real website reply. */
    private fun sendNoAskTurn(question: String, turn: Int): Pair<BraveWebsiteBroker.Request, String> {
        val chat = requireNotNull(owner)
        var catalogInputHistory: List<BraveVisibleMessage>? = null
        if (syntheticDomWitness) compose.runOnIdle {
            check(chat.noLearning && !chat.ghost && chat.messages.lastOrNull()?.role == "assistant")
            val snapshot = chat.messages.toList()
            check(snapshot.none { it.selectedTextReference || it.taskPlan != null || it.taskPlanTaskId != null })
            check(SelectedTextSearch.modelHistory(LocalTaskPlanSession.modelHistory(snapshot)) == snapshot)
            // Same visible-only transformation as Native.complete, before this synthetic user Send.
            catalogInputHistory = snapshot.filterNot { it.id.startsWith("summary-") }.mapNotNull { item ->
                item.displayText?.takeIf { it.isNotBlank() && item.role in setOf("user", "assistant") }
                    ?.let { BraveVisibleMessage(item.role, it, item.attachments.isNotEmpty()) }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput(question)
        compose.onNodeWithContentDescription("Send message").performClick()
        var observed: BraveWebsiteBroker.Request? = null
        var liveSession: String? = null
        // Capture while still pending: completion retires the profile, so activity is checked at observation time.
        compose.waitUntil(15_000) {
            val pending = chat.braveWebsite.pending
            if (observed == null && pending != null && pending.sessionId != null) {
                observed = pending
                liveSession = pending.sessionId?.takeIf { BrowserPrivacy.isSessionActive(it) && BrowserPrivacy.isGhostSession(it) }
            }
            observed != null || chat.error != null || (!chat.busy && chat.submitted >= turn)
        }
        val request = requireNotNull(observed) { "Turn $turn: no live auto-approved website request was observed (error=${chat.error})" }
        val session = requireNotNull(liveSession) { "Turn $turn: the approved request must own an active fresh temporary profile" }
        sessions += session
        assertFalse("Turn $turn must use a fresh profile", sessions.dropLast(1).contains(session))
        compose.onNodeWithText("Send to Ask Brave website?").assertDoesNotExist()
        compose.onNodeWithText("Send shown text").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(question, request.query)
            assertEquals(BraveWebsitePurpose.ANSWER, request.purpose)
            assertNotNull("No-ask approval must be bound to the current consent revision", request.automaticConsentRevision)
            assertTrue(request.automaticHistory); assertNull(request.error); assertFalse(request.manual)
            assertFalse(chat.progressActivity.contains(BraveWebsiteProgressPhase.REVIEW.message))
        }
        if (syntheticDomWitness) recordSyntheticQ4PromptCounts(request, turn + 2, requireNotNull(catalogInputHistory))
        val witness = if (syntheticDomWitness) scheduleSyntheticDomWitness(chat, request, turn) else null
        // Reader90s and broker120s are unchanged. Sampling never accepts a response or restarts the page.
        try { compose.waitUntil(130_000) { !chat.busy } } finally { witness?.close() }
        var answer = ""
        compose.runOnIdle {
            assertNull("Turn $turn website request must complete", chat.error); assertNull(chat.braveWebsite.pending)
            assertFalse("Turn $turn must retire its temporary profile", BrowserPrivacy.isSessionActive(session))
            assertEquals(turn, chat.submitted)
            assertEquals(question, chat.messages.last { it.role == "user" }.text)
            val reply = chat.messages.last()
            assertEquals("assistant", reply.role); assertTrue(reply.text.isNotBlank())
            val decoded = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(reply.text.toByteArray(Charsets.UTF_8))).toString()
            assertEquals(reply.text, decoded)
            answer = reply.text.substringBefore("\n\nSources from Ask Brave:")
        }
        return request to answer
    }

    @Test fun noAskOrdinaryChatCarriesActiveContextAcrossThreeWebsiteTurns() {
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, false).commit())
        UserMemoryStore.setLearning(isolated, ChatProvider.BRAVE, false)
        assertFalse(AssistantHelpSettings.askBeforeOnline(isolated))
        assertFalse(UserMemoryStore.learnsFrom(isolated, ChatProvider.BRAVE))
        compose.runOnIdle { assertTrue(requireNotNull(owner).noLearning); assertFalse(requireNotNull(owner).ghost) }

        val results = CONTINUITY_TURNS.mapIndexed { index, question -> sendNoAskTurn(question, index + 1) }
        val (finalRequest, finalAnswer) = results.last()
        val prompt = requireNotNull(finalRequest.prompt)
        val factLines = CONTINUITY_TURNS.take(2).map { org.json.JSONObject().put("role", "user").put("text", it).toString() }
        val positions = factLines.map { prompt.indexOf(it) }
        val recalls = mapOf(
            "Cedar" to Regex("\\bCedar\\b", RegexOption.IGNORE_CASE),
            "teal" to Regex("\\bteal\\b", RegexOption.IGNORE_CASE),
            "Tuesday" to Regex("\\bTuesday\\b", RegexOption.IGNORE_CASE),
            "3PM" to Regex("(?i)(?:\\b3(?::00)?\\s*p\\.?\\s*m\\b\\.?|\\b15[:.h]00\\b|\\bthree\\s+(?:p\\.?\\s*m\\b|o'clock\\s+in\\s+the\\s+afternoon))"))
        val markup = Regex("<\\s*/?\\s*(?:html|head|body|div|span|script|style|p|a)\\b", RegexOption.IGNORE_CASE)
        // Bounded public synthetic diagnostics, retained before the strict oracles below.
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveContinuityScope", "Actual Ripple composer/conversation/broker/public website DOM; isolated synthetic emulator chat; ask-before-online off; no injected completion")
            results.forEachIndexed { index, (request, answer) ->
                putString("rippleBraveContinuityAnswer${index + 1}", answer.take(2000))
                putInt("rippleBraveContinuityHistoryCount${index + 1}", request.history.size)
                putInt("rippleBraveContinuityPromptLength${index + 1}", request.prompt?.length ?: -1)
            }
            putInt("rippleBraveContinuityDistinctProfiles", sessions.distinct().size)
            putBoolean("rippleBraveContinuityProfilesRetired", sessions.none(BrowserPrivacy::isSessionActive))
            putString("rippleBraveContinuityFactPositions", positions.joinToString(","))
            putString("rippleBraveContinuityRecall", recalls.mapValues { it.value.containsMatchIn(finalAnswer) }.toString())
        })

        assertEquals(3, sessions.distinct().size)
        assertTrue("First turn has no prior history", results.first().first.history.isEmpty())
        assertTrue("Final prompt must carry both earlier visible user turns", positions.all { it >= 0 })
        assertEquals("Earlier visible facts must stay in chronological order", positions.sorted(), positions)
        assertTrue(positions.last() < prompt.indexOf("Current user request:"))
        assertTrue(prompt.endsWith(CONTINUITY_TURNS.last()))
        assertTrue("Final prompt should include an earlier website reply", finalRequest.history.any { it.role == "assistant" })
        recalls.forEach { (fact, pattern) -> assertTrue("Final answer must recall $fact: $finalAnswer", pattern.containsMatchIn(finalAnswer)) }
        assertFalse(finalAnswer.contains("ripple_tool")); assertFalse(finalAnswer.startsWith("Ask Brave proposed"))
        assertFalse("Final answer must be native text, not raw HTML: $finalAnswer", markup.containsMatchIn(finalAnswer))
        compose.runOnIdle {
            val chat = requireNotNull(owner)
            assertEquals(3, chat.messages.count { it.role == "user" }); assertEquals(6, chat.messages.size)
            assertTrue(chat.noLearning)
        }
        compose.onNodeWithTag("chat-message-${requireNotNull(owner).messages.last().id}", useUnmergedTree = true).assertExists()
    }

    /** Exact emulator-only diagnostic. Prior Local/Lumo turns are declared QA seeds, not model results. */
    @Test fun syntheticMixedHistoryQ4UsesExactRoundDomWitness() {
        assertSyntheticPassiveOwnership()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Rendered DOM witness requires its separate exact synthetic opt-in",
            args.getString("rippleBraveDomWitness") == "true")
        assertTrue("Closed checkpoint cleanup must accompany this witness", args.getString("rippleBraveClosedDiagnostics") == "true")
        assertEquals("syntheticMixedHistoryQ4UsesExactRoundDomWitness", testName.methodName)
        assertSyntheticQ4NumericOracleFixtures()
        // Additional exact opt-in affects only this UUID-scoped synthetic context.
        val utilitiesOn = args.getString("rippleBraveUtilitiesOn") == "true"
        assertFalse("Fresh isolated utilities stay off unless this variant explicitly enables them", LocalUtilitySettings.enabled(isolated))
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, false).apply {
                if (utilitiesOn) putBoolean(LocalUtilitySettings.KEY, true)
            }.commit())
        assertEquals(utilitiesOn, LocalUtilitySettings.enabled(isolated))
        UserMemoryStore.setLearning(isolated, ChatProvider.BRAVE, false)
        val q1 = "My test project is Cedar Lantern. I need 3 shelves with 4 hooks on each shelf. My budget is 48 pounds and I have spent 18 pounds. Calculate the total hooks and remaining budget, and include the project name."
        val q2 = "Add 2 hooks to each shelf and reserve 6 pounds for paint. Using the earlier numbers, give the new hook total and the money still uncommitted."
        val q3 = "Change only the project name to Cobalt Kite and the number of shelves to 4. Keep the revised hooks per shelf and all the money figures. Summarize the updated plan."
        val q4 = "Please check the second user message in this conversation. Did your last answer keep the updated number of hooks per shelf? Correct the total if needed."
        compose.runOnIdle {
            val chat = requireNotNull(owner)
            assertTrue(chat.messages.isEmpty()); assertTrue(chat.noLearning); assertFalse(chat.ghost)
            chat.messages.addAll(listOf(LumoMessage("user", q1),
                LumoMessage("assistant", "Project: Cedar Lantern\nTotal hooks: 12 (3 shelves × 4 hooks)\nRemaining budget: £30 (£48 - £18)", replySource = ReplySource.RIPPLE),
                LumoMessage("user", q2),
                LumoMessage("assistant", "Project: Cedar Lantern\nNew hook total: 18 (3 shelves × 6 hooks)\nMoney still uncommitted: £24 (£30 remaining budget - £6 reserved for paint)" +
                    (if (catalogLongFormVariant) "\n\n" + catalogToolHistoryNote else ""), replySource = ReplySource.RIPPLE)))
            syntheticDomWitness = true
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveQ4Scope", "Only declared Cedar Lantern/Cobalt Kite QA history; two seeded prior answers; actual Ripple composer/public Brave website q3 and q4; no injected Brave completion; foreground only")
            putInt("rippleBraveQ4SeededPriorAnswers", 2)
        })
        // Public synthetic replies are retained before semantic oracles, including on an oracle failure.
        fun recordNativeTurn(turn: Int, result: Pair<BraveWebsiteBroker.Request, String>) {
            check(syntheticDomWitness && testName.methodName == "syntheticMixedHistoryQ4UsesExactRoundDomWitness")
            check(args.getString("rippleBraveDomWitness") == "true" && turn in 3..4)
            val request = result.first
            val form = request.textDelivery == BraveTextDelivery.FORM
            check(!catalogLongFormVariant || form)
            check(catalogLongFormVariant || turn != 3 || !form)
            check(request.textDelivery == BraveTextDeliveryPolicy.choose(requireNotNull(request.prompt), false))
            val state = request.textForm
            val flags = listOf(state.fillClaimed, state.fillAcknowledged, state.exactFieldAcknowledged, state.initiallyEmpty, state.activated)
            check(flags.all { it == form })
            val prefix = result.second.take(2000)
            val boundedAnswer = if (prefix.isNotEmpty() && Character.isHighSurrogate(prefix.last())) prefix.dropLast(1) else prefix
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("rippleBraveQ4NativeTurn", org.json.JSONObject().put("turn", turn)
                    .put("answer", boundedAnswer).put("promptLength", requireNotNull(result.first.prompt).length)
                    .put("historyCount", result.first.history.size)
                    .put("requestDelivery", if (form) "form" else "get")
                    .put("formFillClaimed", state.fillClaimed).put("formFillAcknowledged", state.fillAcknowledged)
                    .put("formExactFieldAcknowledged", state.exactFieldAcknowledged).put("formInitiallyEmpty", state.initiallyEmpty)
                    .put("formActivated", state.activated).toString())
            })
        }
        val third = sendNoAskTurn(q3, 1)
        recordNativeTurn(3, third)
        val fourth = sendNoAskTurn(q4, 2)
        recordNativeTurn(4, fourth)
        // Retain both actual native replies before checking live q3 semantics; neither oracle is dropped.
        assertFalse("Actual q3 summary must not propose an unrequested tool", third.second.contains("ripple_tool"))
        assertTrue("Actual q3 must use the updated project name", third.second.contains("Cobalt Kite", true))
        assertTrue("Actual q3 must contain 24 hooks and 24 pounds remaining",
            syntheticQ4Has24TotalHooks(third.second) &&
                Regex("""(?i)£\s*24|24\s*(?:pounds|GBP)""").containsMatchIn(third.second))
        val prompt = requireNotNull(fourth.first.prompt)
        listOf(q1, q2, q3).forEach { question ->
            assertTrue("Each earlier whole synthetic user turn must be present",
                prompt.contains(org.json.JSONObject().put("role", "user").put("text", question).toString()))
        }
        assertTrue(prompt.endsWith(q4))
        assertTrue("Actual q4 must explicitly retain the second message's six hooks per shelf",
            syntheticQ4HasSixHooksPerShelf(fourth.second))
        assertTrue("Actual q4 must retain the third message's four shelves",
            Regex("""(?i)(?:\b4\b|\bfour\b)[\s*_:`|,-]{0,12}\bshelves\b|\bshelves\b[\s*_:`|,-]{0,12}(?:\b4\b|\bfour\b)""").containsMatchIn(fourth.second) ||
                syntheticQ4Has24TotalHooks(fourth.second, requireShelfProduct = true))
        assertTrue("Actual q4 must retain the current total of 24 hooks",
            syntheticQ4Has24TotalHooks(fourth.second))
        assertFalse("Actual q4 summary must not propose an unrequested tool", fourth.second.contains("ripple_tool"))
        compose.runOnIdle {
            val chat = requireNotNull(owner)
            assertEquals(2, chat.submitted); assertEquals(8, chat.messages.size)
            assertEquals(4, chat.messages.count { it.role == "user" })
            assertEquals(2, sessions.distinct().size); assertTrue(sessions.none(BrowserPrivacy::isSessionActive))
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putBoolean("rippleBraveQ4ActualRepliesPassed", true)
            putInt("rippleBraveQ4NativeMessages", 8)
        })
    }

    /** Bound numbers directly to units; horizontal separators cannot cross a line into another quantity. */
    private fun syntheticQ4HasSixHooksPerShelf(answer: String): Boolean =
        Regex("""(?i)(?:\b6\b|\bsix\b)[ \t*_:`|,-]{0,12}(?:hooks?[ \t*_:`|,-]{0,12})?(?:per|on each)[ \t*_:`|,-]{0,12}shelf\b|\bhooks?[ \t*_:`|,-]{0,12}per[ \t*_:`|,-]{0,12}shelf[ \t*_:`|,-]{0,12}(?:6\b|six\b)|(?:\b6\b|\bsix\b)[ \t*_:`|,-]{0,12}hooks?[ \t*_:`|,-]{0,12}/[ \t*_:`|,-]{0,12}shelf\b""").containsMatchIn(answer)

    private fun syntheticQ4Has24TotalHooks(answer: String, requireShelfProduct: Boolean = false): Boolean {
        // A comma separates quantities; currency prefixes/suffixes cannot supply a hook count.
        val beforeCurrency = Regex("""(?i)(?:[£€${'$'}¥]|\b(?:GBP|USD|EUR))[ \t*_:`|-]*$""")
        val afterCurrency = Regex("""(?i)^[ \t*_:`|-]*(?:pounds?\b|GBP\b|USD\b|EUR\b|dollars?\b)""")
        // Same-clause six-hooks/shelf binds the explicit current total to 4 shelves × 6 hooks.
        // Bare numbers, old counts and currency cannot establish this product.
        val shelfProduct = Regex("""(?i)\b24\b[ \t*_:`|-]{1,12}total[ \t*_:`|-]{0,12}\([ \t]*4[ \t]*[×x][ \t]*6[ \t]*\)""")
            .findAll(answer).any { match ->
                val clauseStart = answer.lastIndexOfAny(charArrayOf('.', ';', '\n'), match.range.first) + 1
                val clauseEnd = answer.indexOfAny(charArrayOf('.', ';', '\n'), match.range.last + 1).let { if (it < 0) answer.length else it }
                val clause = answer.substring(clauseStart, clauseEnd)
                syntheticQ4HasSixHooksPerShelf(answer.substring(clauseStart, match.range.first)) &&
                    !Regex("""(?i)\b(?:old|previous|stale|formerly|budget|money|spent|pounds?|GBP|USD|EUR|dollars?)\b|[£€${'$'}¥]""").containsMatchIn(clause) &&
                    !beforeCurrency.containsMatchIn(answer.substring(0, match.range.first)) &&
                    !afterCurrency.containsMatchIn(answer.substring(match.range.last + 1))
            }
        if (requireShelfProduct) return shelfProduct
        return shelfProduct || Regex("""(?i)\b24\b[ \t*_:`|-]{0,12}(?:total[ \t*_:`|-]{0,12})?\bhooks?\b|\bhooks?\b[ \t*_:`|-]{0,12}\b24\b|\bnew[ \t*_:`|-]{1,12}hooks?\b[ \t*_:`|-]{1,12}total\b[ \t*_:`|-]{0,12}\b24\b""")
            .findAll(answer).any { match ->
                val number = match.range.first + match.value.indexOf("24")
                !beforeCurrency.containsMatchIn(answer.substring(0, number)) &&
                    !afterCurrency.containsMatchIn(answer.substring(number + 2))
            }
    }

    /** Pure fixture checks run before either actual website turn; test count and transport stay unchanged. */
    private fun assertSyntheticQ4NumericOracleFixtures() {
        // Exact actual q3 answer from the public utilities-ON witness; not an injected completion.
        val observedQ3 = "Project: Cobalt Kite\n\n4 shelves × 6 hooks each = 24 total hooks\n\nBudget: £48, spent £18, reserved £6 for paint → £24 still uncommitted\n\nAll money figures unchanged from the prior revision."
        assertTrue(syntheticQ4Has24TotalHooks(observedQ3))
        assertTrue(Regex("""(?i)£\s*24|24\s*(?:pounds|GBP)""").containsMatchIn(observedQ3))
        // Exact actual public r10 q3; the new hook-total label stays bound to hooks, not currency.
        val observedR10 = "Project: Cobalt Kite\n\nShelves: 4\n\nHooks per shelf: 6 (kept from the revised plan)\n\nNew hook total: 24 (4 shelves × 6 hooks)\n\nMoney still uncommitted: £24 (£30 remaining budget − £6 reserved for paint)\n\nOnly the project name and shelf count changed; the hooks-per-shelf figure (6) and all money figures (£30 remaining, £6 paint, £24 uncommitted) are carried over unchanged. The only value that shifts is the total hook count, which rises from 18 to 24 because there is now a fourth shelf."
        assertTrue(syntheticQ4Has24TotalHooks(observedR10))
        assertTrue(syntheticQ4HasSixHooksPerShelf(observedR10))
        // Exact actual public R18 q4; the product needs the existing six-hooks-per-shelf proof.
        val observedR18 = "Yes — the second user message (\"Add 2 hooks to each shelf…\") set hooks per shelf to 6 (4 + 2), and the last answer correctly kept 6 hooks per shelf and computed 24 total (4 × 6). No correction needed."
        assertTrue(syntheticQ4HasSixHooksPerShelf(observedR18))
        assertTrue(syntheticQ4Has24TotalHooks(observedR18))
        assertTrue(syntheticQ4Has24TotalHooks(observedR18, requireShelfProduct = true))
        for (wrongProduct in listOf(
            "6 hooks per shelf and computed 24 total (3 × 8).",
            "6 hooks per shelf and computed 24 total (6 × 4).",
            "6 hooks per shelf and computed 24 total (4 × 4).",
            "6 hooks per shelf and computed 18 total (3 × 6).",
            "6 hooks per shelf and computed 124 total (4 × 6).",
            "6 hooks per shelf and computed £24 total (4 × 6).",
            "6 hooks per shelf and computed 24 total (4 × 6) pounds.",
            "6 hooks per shelf and old 24 total (4 × 6); current total: 18.",
            "6 hooks per shelf and previous 24 total (4 × 6); new total: 18.",
            "6 hooks per shelf and budget 24 total (4 × 6).",
            "6 hooks per shelf; unrelated count: 24.",
            "6 hooks per shelf; apples: 24 total (4 × 6).",
            "6 hooks per shelf and computed 24.",
            "4 hooks per shelf and computed 24 total (4 × 6).")) {
            assertFalse("Unrelated, stale or wrong product cannot prove four shelves", syntheticQ4Has24TotalHooks(wrongProduct, requireShelfProduct = true))
            assertFalse("Unrelated, stale or wrong product cannot prove 24 current hooks", syntheticQ4Has24TotalHooks(wrongProduct))
        }
        val positives = listOf(
            "Project: Cobalt Kite\nShelves: 4\nHooks per shelf: 6 (kept from the revised plan)\nTotal hooks: 24 (4 shelves × 6 hooks)\nBudget: £48\nSpent: £18\nRemaining budget: £30\nReserved for paint: £6\nMoney still uncommitted: £24 (£30 − £6)",
            "Yes — the last answer correctly kept the revised hooks-per-shelf figure. The second user message added 2 hooks to each shelf (4 → 6 hooks/shelf), and the final answer carried that forward: 4 shelves × 6 hooks = 24 total hooks. No correction is needed.",
            "Four shelves, six hooks per shelf, 24 hooks.",
            "4 shelves; 6 hook/shelf; 24 total hook.",
            "4 shelves; **6 hooks / shelf**; **24 total hooks**.",
            "Shelves: 4; hooks per shelf: 6; total hooks: 24.")
        positives.forEach { answer ->
            assertTrue("Six-per-shelf fixture must be accepted", syntheticQ4HasSixHooksPerShelf(answer))
            assertTrue("24-hook-total fixture must be accepted", syntheticQ4Has24TotalHooks(answer))
        }
        val oldCounts = "4 shelves; 4 hooks/shelf; 18 total hooks; budget: 24 pounds."
        assertFalse(syntheticQ4HasSixHooksPerShelf(oldCounts))
        assertFalse(syntheticQ4Has24TotalHooks(oldCounts))
        assertFalse(syntheticQ4HasSixHooksPerShelf("4 shelves; 4 hooks per shelf; 24 total hooks."))
        for (wrongTotal in listOf("4 shelves; 6 hooks/shelf; new hook total: 18; budget: £24.",
            "4 shelves; 6 hooks/shelf; new hook total: £24; actual hooks: 18.",
            "4 shelves; 6 hooks/shelf; new hook total: 24 pounds; actual hooks: 18.",
            "4 shelves; 6 hooks/shelf; new hook total: 124; budget: £24.",
            "4 shelves; 6 hooks/shelf; old hook total: 24; new hook total: 18.",
            "4 shelves; 6 hooks/shelf; new hook total:\n24; budget: £24.",
            "4 shelves; 6 hooks/shelf; 18 total hooks; budget: £24.",
            "4 shelves; 6 hooks/shelf; 18 total hooks; budget: 24 pounds.",
            "4 shelves; 6 hooks/shelf; 30 total hooks; budget: £24.",
            "4 shelves; 6 hooks/shelf; budget: £24; hooks: 18.",
            "4 shelves; 6 hooks/shelf; budget: £24, hooks: 18.",
            "4 shelves; 6 hooks/shelf; budget: £ 24 hooks: 18.",
            "4 shelves; 6 hooks/shelf; budget: GBP24 hooks: 18.",
            "4 shelves; 6 hooks/shelf; budget: GBP 24 hooks: 18.",
            "4 shelves; 6 hooks/shelf; budget: 24 pounds, hooks: 18.",
            "4 shelves; 6 hooks/shelf; hooks: 24 pounds; actual total: 18.",
            "4 shelves; 6 hooks/shelf; 18 total hooks; budget: 24\nhooks: 18.",
            "4 shelves; 6 hooks/shelf; 124 total hooks.")) {
            assertTrue(syntheticQ4HasSixHooksPerShelf(wrongTotal))
            assertFalse("An old total or monetary 24 must not count as 24 hooks", syntheticQ4Has24TotalHooks(wrongTotal))
        }
    }

    private fun assertSyntheticPassiveOwnership() {
        fun attempt() = SyntheticBraveTextFormAttempt(BraveWebsiteBroker.Request("Synthetic", emptyList(), BraveWebsitePurpose.ANSWER, emptySet(), {}))
        fun proof() = org.json.JSONObject().put("state", "blocked_prior_round").apply {
            for (key in listOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions")) put(key, 1)
            for (key in listOf("documentMarked", "uniqueOwnedRound", "activationPresent", "attachmentsAbsent")) put(key, true)
        }
        val page = Any(); val other = Any()
        val good = attempt(); assertTrue(good.bind(page)); assertTrue(good.claimFill(page)); good.fieldFilled(0, 0, true)
        assertFalse(good.canAdopt(other, proof()))
        for (key in listOf("documentMarked", "uniqueOwnedRound", "activationPresent", "attachmentsAbsent"))
            assertFalse(good.canAdopt(page, proof().put(key, false)))
        for (key in listOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions"))
            assertFalse(good.canAdopt(page, proof().put(key, 2)))
        val noFill = attempt(); noFill.bind(page); assertFalse(noFill.canAdopt(page, proof()))
        val notExact = attempt(); notExact.bind(page); notExact.claimFill(page); notExact.fieldFilled(0, 0, false); assertFalse(notExact.canAdopt(page, proof()))
        val preexisting = attempt(); preexisting.bind(page); preexisting.claimFill(page); preexisting.fieldFilled(1, 0, true); assertFalse(preexisting.canAdopt(page, proof()))
        val notice = attempt(); notice.bind(page); assertTrue(notice.claimNotice()); assertFalse(notice.claimFill(page)); assertFalse(notice.canAdopt(page, proof()))
        val lost = attempt(); lost.bind(page); assertTrue(lost.claimFill(page)); assertFalse(lost.claimFill(page))
        assertFalse(lost.claim()); assertFalse(lost.claimNotice()); assertFalse(lost.canAdopt(page, proof()))
        assertFalse(lost.bind(other)); assertFalse(lost.claimFill(other))
        val twice = attempt(); twice.bind(page); twice.claimFill(page); twice.fieldFilled(0, 0, true)
        assertTrue(runCatching { twice.fieldFilled(0, 0, true) }.isFailure)
        assertTrue(good.adopt(page, proof())); assertFalse(good.claimFill(page)); assertFalse(good.claim()); assertFalse(good.claimNotice())
        assertFalse(good.adopt(page, proof())); assertFalse(good.bind(other)); assertFalse(good.canAdopt(other, proof()))
    }

    /** Fixed typed synthetic form-attempt witness; no prompt/URL/DOM strings leave this fixture. */
    private fun recordSyntheticTextFormAttempt(request: BraveWebsiteBroker.Request, record: org.json.JSONObject) {
        check(textFormVariant && syntheticDomWitness && testName.methodName == "syntheticMixedHistoryQ4UsesExactRoundDomWitness")
        check(InstrumentationRegistry.getArguments().getString("rippleBraveTextForm") == "true")
        check((textFormAttempts[request]?.attempted == true || textFormAttempts[request]?.passiveAdopted == true) && owner?.noLearning == true && owner?.ghost == false)
        val turn = requireNotNull(owner).submitted + 2
        check(turn in 3..4 && record.keys().asSequence().toSet() == setOf("delivery", "askAttempts", "gestureAccepted", "readerStarted", "fieldChars", "promptChars", "metricsNoticeAttempts", "publicLandingOnly"))
        record.put("turn", turn)
        require(record.toString().length <= 2048)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveQ4TextFormAttempt", record.toString())
        })
    }

    /** Fixed counts from the still-refused current synthetic landing page; no text, hashes, URLs or attributes. */
    private fun recordSyntheticTextFormPriorRound(request: BraveWebsiteBroker.Request, record: org.json.JSONObject) {
        check(textFormVariant && syntheticDomWitness && testName.methodName == "syntheticMixedHistoryQ4UsesExactRoundDomWitness")
        check(InstrumentationRegistry.getArguments().getString("rippleBraveTextForm") == "true")
        val chat = requireNotNull(owner)
        check(chat.noLearning && !chat.ghost && chat.braveWebsite.pending === request && chat.braveWebsite.current(request))
        check(textFormAttempts[request]?.attempted == false && BrowserPrivacy.isGhostSession(request.sessionId))
        check(request.purpose == BraveWebsitePurpose.ANSWER && request.imageUpload == null)
        check(record.keys().asSequence().toSet() == setOf("state", "rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions",
            "fieldMutationAcks", "exactFieldAcks", "firstMutationRoundsBefore", "firstMutationUserBubblesBefore",
            "noticeAttempts", "acceptedNoticeGestures", "askAttempted", "fillClaimed", "documentMarked", "uniqueOwnedRound", "activationPresent", "attachmentsAbsent"))
        check(record.getString("state") in setOf("blocked_prior_round", "passive_current_round"))
        check((record.getString("state") == "passive_current_round") == (textFormAttempts[request]?.passiveAdopted == true))
        val turn = chat.submitted + 2; check(turn in 3..4)
        record.put("turn", turn)
        require(record.toString().length <= 1024)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveQ4TextFormPriorRound", record.toString())
        })
    }

    /** Counts only from the admitted public synthetic request, retained even if its website reply fails. */
    private fun recordSyntheticQ4PromptCounts(request: BraveWebsiteBroker.Request, turn: Int, originalHistory: List<BraveVisibleMessage>) {
        check(syntheticDomWitness && testName.methodName == "syntheticMixedHistoryQ4UsesExactRoundDomWitness")
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("rippleBraveDomWitness") == "true" && turn in 3..4)
        check(owner?.noLearning == true && owner?.ghost == false && request.purpose == BraveWebsitePurpose.ANSWER &&
            request.imageUpload == null && request.automaticHistory && request.automaticConsentRevision != null)
        val prompt = requireNotNull(request.prompt)
        val utilities = LocalUtilitySettings.enabled(isolated)
        check(utilities == (args.getString("rippleBraveUtilitiesOn") == "true"))
        val chat = requireNotNull(owner)
        compose.runOnIdle {
            val latest = chat.messages.last { it.role == "user" }
            check(latest.displayText == request.query && latest.attachments.isEmpty())
            check(!latest.selectedTextReference && latest.taskPlan == null && latest.taskPlanTaskId == null)
        }
        // This fitting synthetic fixture must preserve its complete native policy input, not a truncated proxy.
        check(originalHistory.size == 2 * (turn - 1) && request.history == originalHistory)
        val expectedTools = if (utilities) setOf(BraveToolName.PDF, BraveToolName.TEXT, BraveToolName.FILE, BraveToolName.IMAGE)
            else setOf(BraveToolName.PDF)
        check(request.tools == expectedTools)
        val catalog = request.toolCatalog
        val fullCatalog = BraveWebsiteToolCatalog.describe(isolated, request.tools)
        val validation = BraveWebsiteToolCatalog.VALIDATION
        check(catalog == BraveWebsiteToolCatalog.select(isolated, request.tools, request.query, originalHistory, false))
        val catalogKind = when (catalog) {
            validation -> "compact"
            fullCatalog -> "full"
            else -> error("The selected synthetic catalog must be exact")
        }
        val toolHistoryMentionPresent = originalHistory.any { it.role == "assistant" && it.text.endsWith("\n\n" + catalogToolHistoryNote) }
        check(toolHistoryMentionPresent == catalogLongFormVariant)
        val encodedUrlBytes = AskBraveBrowser.textUrl(prompt).toByteArray(Charsets.UTF_8).size
        check(request.textDelivery == BraveTextDeliveryPolicy.choose(prompt, false))
        if (catalogLongFormVariant) {
            check(catalogKind == "full" && request.textDelivery == BraveTextDelivery.FORM)
            check(encodedUrlBytes >= BraveTextDeliveryPolicy.FORM_URL_BYTES)
        } else if (turn == 3) {
            check(catalogKind == "compact" && request.textDelivery == BraveTextDelivery.GET)
            check(encodedUrlBytes < BraveTextDeliveryPolicy.FORM_URL_BYTES)
        } else {
            // Catalog selection and delivery size are independent native policies on the actual follow-up.
            check((request.textDelivery == BraveTextDelivery.FORM) == (encodedUrlBytes >= BraveTextDeliveryPolicy.FORM_URL_BYTES))
        }
        val detail = catalogKind == "full"
        check(prompt.contains("Enabled local tool names: " + request.tools.joinToString { it.key } + "."))
        check(prompt.contains("return ONLY {\"ripple_tool\":{\"name\":\"one enabled name\",\"arguments\":{\"request\":\"one exact operation for the user to review\"}}}."))
        check(prompt.contains("The user must review and send it in Ripple. You cannot authorize actions, change settings, access files or execute tools. Do not claim an operation ran. Otherwise answer normally."))
        check(prompt.contains(validation))
        val text = BraveToolName.TEXT in request.tools && catalog.contains("Text commands use exactly:")
        val file = BraveToolName.FILE in request.tools && catalog.contains("File byte commands:")
        val image = BraveToolName.IMAGE in request.tools && catalog.contains("Image operations:")
        val document = BraveToolName.PDF in request.tools && catalog.contains("Document operation IDs:")
        check(text == (utilities && detail) && file == (utilities && detail) && image == (utilities && detail) && document == detail)
        check(BrowserPrivacySettings.automaticAdBlockRetry(isolated) != noPageRetryVariant)
        val row = org.json.JSONObject().put("turn", turn).put("utilitiesEnabled", utilities)
            .put("chars", prompt.length).put("utf8Bytes", prompt.toByteArray(Charsets.UTF_8).size)
            .put("encodedUrlBytes", AskBraveBrowser.textUrl(prompt).toByteArray(Charsets.UTF_8).size)
            .put("historyRoleRecords", request.history.size)
            .put("toolCatalogChars", catalog.length).put("toolCatalogUtf8Bytes", catalog.toByteArray(Charsets.UTF_8).size)
            .put("textUtilityCatalog", text).put("fileUtilityCatalog", file)
            .put("imageUtilityCatalog", image).put("documentCatalog", document)
            .put("pageRetryEnabled", BrowserPrivacySettings.automaticAdBlockRetry(isolated))
            .put("catalogKind", catalogKind).put("catalogMatchesPolicy", true).put("headerAndValidationPresent", true)
            .put("catalogVariant", if (catalogLongFormVariant) "tool_history" else "ordinary")
            .put("toolHistoryMentionPresent", toolHistoryMentionPresent)
            .put("requestDelivery", if (request.textDelivery == BraveTextDelivery.FORM) "form" else "get")
            .put("currentAttachmentsKnown", true).put("currentAttachmentsPresent", false)
            .put("catalogPolicyHistoryRecords", originalHistory.size).put("enabledToolCount", request.tools.size)
            .put("validationChars", validation.length).put("validationUtf8Bytes", validation.toByteArray(Charsets.UTF_8).size)
            .put("fullCatalogChars", fullCatalog.length).put("fullCatalogUtf8Bytes", fullCatalog.toByteArray(Charsets.UTF_8).size)
        require(row.toString().length <= 2048)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveQ4PromptCounts", row.toString())
        })
    }

    /** No navigation, input, style mutation, network or app-state access; current request only. */
    private fun scheduleSyntheticDomWitness(chat: LumoConversation, request: BraveWebsiteBroker.Request, turn: Int): java.io.Closeable {
        check(syntheticDomWitness && testName.methodName == "syntheticMixedHistoryQ4UsesExactRoundDomWitness")
        check(InstrumentationRegistry.getArguments().getString("rippleBraveDomWitness") == "true")
        val expected = requireNotNull(request.prompt)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val pending = mutableListOf<Runnable>()
        var closed = false
        fun current(): Boolean = !closed && owner === chat && chat.noLearning && !chat.ghost &&
            compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            chat.braveWebsite.pending === request && chat.braveWebsite.current(request) &&
            request.prompt == expected && request.purpose == BraveWebsitePurpose.ANSWER && request.imageUpload == null &&
            !request.manual && !request.automaticPaused && request.sessionId != null &&
            BrowserPrivacy.isSessionActive(request.sessionId) && BrowserPrivacy.isGhostSession(request.sessionId)
        fun report(seconds: Int, record: org.json.JSONObject) {
            if (!current()) return
            require(record.toString().length <= 12_000)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("rippleBraveQ4DomWitness", org.json.JSONObject().put("turn", turn)
                    .put("scheduledSeconds", seconds).put("data", record).toString())
            })
        }
        val script = """
            (()=>{
              const expected=${org.json.JSONObject.quote(expected)};
              const href=location.href;
              if(href==='about:blank')return {state:'page'};
              const u=new URL(href);
              if(u.protocol!=='https:'||u.hostname!=='search.brave.com'||(u.port&&u.port!=='443')||!['/ask','/ask/'].includes(u.pathname)||u.username||u.password)return {state:'origin'};
              const visible=e=>{if(!e||!e.isConnected||!e.getClientRects().length)return false;const s=getComputedStyle(e);return s.display!=='none'&&s.visibility!=='hidden'&&s.opacity!=='0';};
              const rounds=Array.from(document.querySelectorAll('.tap-round')).filter(e=>visible(e)&&(!e.parentElement||!e.parentElement.closest('.tap-round')));
              const r=rounds[rounds.length-1];if(!r)return {state:'round'};
              const owned=e=>e.closest('.tap-round')===r;
              const questions=Array.from(r.querySelectorAll('.message.user .user-bubble-text')).filter(e=>visible(e)&&owned(e));
              if(questions.length!==1||questions[0].innerText.trim()!==expected.trim())return {state:'question'};
              const own=selector=>Array.from(r.querySelectorAll(selector)).filter(owned);
              const combined=own('.message.assistant.llm-output');
              const bounded=n=>Math.min(n,256);
              const counts={rounds:bounded(rounds.length),questions:bounded(questions.length),assistant:bounded(own('.message.assistant').length),output:bounded(own('.llm-output').length),combined:bounded(combined.length),visibleCombined:bounded(combined.filter(visible).length),nestedCombined:bounded(Array.from(r.querySelectorAll('.message.assistant.llm-output')).filter(e=>!owned(e)).length),pre:bounded(own('pre').length),code:bounded(own('code').length),alerts:bounded(own('[role="alert"],.error,.error-message,.message.error,.alert').length),statuses:bounded(own('[role="status"]').length)};
              const gates={exactQuestion:true,completeClass:r.classList.contains('is-complete'),busyFalse:own('.reasoning[aria-busy="false"]').length>0,retryVisible:own('.tap-round-footer button[aria-label="Try again"]').some(visible),stopVisible:Array.from(document.querySelectorAll('button')).some(e=>visible(e)&&/^(stop|stop generating)$/i.test(e.getAttribute('aria-label')||e.innerText.trim()))};
              const elements=own('.message.assistant,.llm-output').filter(e=>!e.closest('.message.user')).slice(0,8).map(e=>({tag:/^[a-z0-9-]{1,16}$/.test(e.tagName.toLowerCase())?e.tagName.toLowerCase():'other',classes:Array.from(e.classList).filter(c=>/^[a-zA-Z][a-zA-Z0-9_-]{0,47}$/.test(c)&&!/(account|session|conversation|profile|token|auth)/i.test(c)).slice(0,8),visible:visible(e),hasText:!!e.innerText.trim()}));
              const statusText=[];
              for(const e of own('[role="alert"],[role="status"],.error,.error-message,.message.error,.alert')){
                if(statusText.length===3)break;
                if(!visible(e)||e.closest('.message.user,.user-bubble-text,header,nav,form')||e.querySelector('.message.user,.user-bubble-text,header,nav,form,input,textarea,a[href]'))continue;
                const text=e.innerText.replace(/\s+/g,' ').trim();
                if(!text||text.length>240||/[<>@]|https?:|www\.|Current user request:|Cedar|Cobalt|"role"|"text"/i.test(text)||expected.includes(text))continue;
                if(!statusText.includes(text))statusText.push(text);
              }
              return {state:'observed',gates,counts,elements,statusText};
            })()
        """.trimIndent()
        for (seconds in listOf(10, 40, 80)) {
            val sample = Runnable {
                if (!current()) return@Runnable
                val views = mutableListOf<android.webkit.WebView>()
                var visited = 0
                fun find(view: android.view.View) {
                    check(++visited <= 512) { "Bounded synthetic view tree required" }
                    if (view is android.webkit.WebView) views += view
                    else if (view is android.view.ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index))
                }
                if (runCatching { find(compose.activity.window.decorView) }.isFailure) {
                    report(seconds, org.json.JSONObject().put("state", "view-bound")); return@Runnable
                }
                val view = views.singleOrNull()?.takeIf { it.isAttachedToWindow && BraveWebsiteContract.publicPage(it.url) }
                if (view == null) { report(seconds, org.json.JSONObject().put("state", "no-owned-view")); return@Runnable }
                val document = view.url
                var returned = false
                val timeout = Runnable { if (!returned) { returned = true; if (current()) report(seconds, org.json.JSONObject().put("state", "callback-timeout")) } }
                pending += timeout; handler.postDelayed(timeout, 1_500)
                try { view.evaluateJavascript(script) { raw ->
                    if (returned) return@evaluateJavascript
                    returned = true; handler.removeCallbacks(timeout)
                    if (!current() || !view.isAttachedToWindow || view.url != document || !BraveWebsiteContract.publicPage(view.url)) return@evaluateJavascript
                    val record = runCatching {
                        require(raw.length <= 72_000)
                        val value = org.json.JSONTokener(raw).nextValue()
                        val data = when (value) { is org.json.JSONObject -> value; is String -> org.json.JSONObject(value); else -> error("No record") }
                        validateSyntheticDomWitness(data)
                        data
                    }.getOrElse { org.json.JSONObject().put("state", "format") }
                    report(seconds, record)
                } } catch (_: Exception) {
                    returned = true; handler.removeCallbacks(timeout)
                    report(seconds, org.json.JSONObject().put("state", "evaluation"))
                }
            }
            pending += sample; handler.postDelayed(sample, seconds * 1_000L)
        }
        return java.io.Closeable { compose.runOnUiThread { closed = true; pending.forEach(handler::removeCallbacks); pending.clear() } }
    }

    /** Website output is untrusted even in synthetic QA; retain a small fixed shape only. */
    private fun validateSyntheticDomWitness(row: org.json.JSONObject) {
        val state = row.getString("state")
        if (state != "observed") { require(row.keys().asSequence().toSet() == setOf("state") && state in setOf("page", "origin", "round", "question")); return }
        require(row.keys().asSequence().toSet() == setOf("state", "gates", "counts", "elements", "statusText"))
        val gates = row.getJSONObject("gates")
        require(gates.keys().asSequence().toSet() == setOf("exactQuestion", "completeClass", "busyFalse", "retryVisible", "stopVisible"))
        gates.keys().forEach { require(gates.get(it) is Boolean) }; require(gates.getBoolean("exactQuestion"))
        val counts = row.getJSONObject("counts")
        require(counts.keys().asSequence().toSet() == setOf("rounds", "questions", "assistant", "output", "combined", "visibleCombined", "nestedCombined", "pre", "code", "alerts", "statuses"))
        counts.keys().forEach { require(counts.get(it) is Int && counts.getInt(it) in 0..256) }
        val elements = row.getJSONArray("elements"); require(elements.length() <= 8)
        for (index in 0 until elements.length()) {
            val element = elements.getJSONObject(index)
            require(element.keys().asSequence().toSet() == setOf("tag", "classes", "visible", "hasText"))
            require(element.getString("tag").matches(Regex("[a-z0-9-]{1,16}")))
            require(element.get("visible") is Boolean && element.get("hasText") is Boolean)
            val classes = element.getJSONArray("classes"); require(classes.length() <= 8)
            for (c in 0 until classes.length()) {
                val value = classes.getString(c)
                require(value.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]{0,47}")) &&
                    !Regex("account|session|conversation|profile|token|auth", RegexOption.IGNORE_CASE).containsMatchIn(value))
            }
        }
        val statuses = row.getJSONArray("statusText"); require(statuses.length() <= 3)
        for (index in 0 until statuses.length()) {
            val text = statuses.getString(index)
            require(text.length in 1..240 && text.none(Char::isISOControl))
            require(!Regex("[<>@]|https?:|www\\.|Current user request:|Cedar|Cobalt|\\\"role\\\"|\\\"text\\\"", RegexOption.IGNORE_CASE).containsMatchIn(text))
        }
    }

    @Test fun selectedSyntheticCropUploadsAutomaticallyAndReturnsToNativeTranscript() {
        runSelectedSyntheticCrop(askOnline = true)
    }
    @Test fun selectedSyntheticCropWithResolvedPhotoChoiceNeedsNoSecondWebsiteApproval() {
        assumeTrue("No-second-consent image acceptance requires its separate explicit opt-in",
            InstrumentationRegistry.getArguments().getString("rippleBraveCaptureImageNoAskOnlineAcceptance") == "true")
        runSelectedSyntheticCrop(askOnline = false)
    }
    private fun runSelectedSyntheticCrop(askOnline: Boolean) {
        assumeTrue("Actual image upload requires its additional explicit online opt-in",
            InstrumentationRegistry.getArguments().getString("rippleBraveCaptureImageOnlineAcceptance") == "true")
        // Both variants use isolated synthetic preferences. The ask=true variant retains its
        // original crop preview/CTA; ask=false must rely on the real resolved photo capability.
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putString(OnlineMediaSettings.MODE_KEY, OnlineMediaMode.ERASE_METADATA.key)
            .putBoolean(OnlineMediaSettings.ASK_KEY, false)
            .putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, askOnline).commit())
        val crop = Bitmap.createBitmap(512, 320, Bitmap.Config.ARGB_8888)
        Canvas(crop).apply {
            drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.RED; drawCircle(128f, 160f, 80f, paint)
            paint.color = Color.BLUE; drawRect(300f, 80f, 460f, 240f, paint)
        }
        val pauses = AtomicInteger()
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) pauses.incrementAndGet() }
        lateinit var chat: LumoConversation
        var request: BraveWebsiteBroker.Request? = null
        var uploadUri: Uri? = null
        try {
            compose.runOnUiThread {
                owner?.close()
                compose.activity.lifecycle.addObserver(observer)
                chat = LumoConversation(isolated, null, crop, homeChat = true,
                    provider = ChatProvider.BRAVE, braveCaptureImage = true, initiallyNoLearning = true)
                captureOwner = chat
            }
            compose.waitUntil(15_000) { chat.braveWebsite.pending != null || !chat.busy && chat.submitted > 0 }
            lateinit var imageRequest: BraveWebsiteBroker.Request
            compose.runOnIdle {
                assertNull(chat.error)
                imageRequest = requireNotNull(chat.braveWebsite.pending)
                request = imageRequest
                assertEquals(BraveWebsitePurpose.CAPTURE_IMAGE, imageRequest.purpose)
                assertEquals("Explain this selected area.", imageRequest.query)
                assertTrue(imageRequest.history.isEmpty()); assertTrue(imageRequest.tools.isEmpty())
                if (askOnline) {
                    assertNull(imageRequest.prompt); assertNull(imageRequest.sessionId)
                    assertFalse(imageRequest.imageSubmitted)
                } else {
                    assertNotNull("The resolved crop must not require a second website approval", imageRequest.prompt)
                    val session = requireNotNull(imageRequest.sessionId)
                    assertTrue(BrowserPrivacy.isSessionActive(session)); assertTrue(BrowserPrivacy.isGhostSession(session))
                    assertTrue(chat.braveWebsite.current(imageRequest))
                    assertFalse(chat.progressActivity.contains(BraveWebsiteProgressPhase.REVIEW.message))
                    sessions += session
                }
                assertFalse(imageRequest.manual)
                val upload = requireNotNull(imageRequest.imageUpload)
                assertEquals(AskBraveBrowser.NAME, upload.engineName)
                if (askOnline) assertTrue(upload.canOffer(AskBraveBrowser.LANDING_URL, AskBraveBrowser.NAME))
                uploadUri = upload.uri
                val user = chat.messages.single { it.role == "user" }
                assertEquals(1, user.attachments.single().images.size)
            }
            // Verify the actual outgoing capability is this fixture's pixels, before terminal cleanup.
            val outgoing = isolated.contentResolver.openInputStream(requireNotNull(uploadUri))!!.use { it.readBytes() }
            assertTrue(outgoing.size in 1..4 * 1024 * 1024)
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(outgoing, 0, outgoing.size))
            try {
                assertEquals(512, decoded.width); assertEquals(320, decoded.height)
                val red = decoded.getPixel(128, 160); val blue = decoded.getPixel(380, 160)
                assertTrue(Color.red(red) > 220 && Color.green(red) < 35 && Color.blue(red) < 35)
                assertTrue(Color.blue(blue) > 220 && Color.green(blue) < 35 && Color.red(blue) < 35)
            } finally { decoded.recycle(); outgoing.fill(0) }
            if (askOnline) {
                compose.onNodeWithText("Send to Ask Brave website?").assertIsDisplayed()
                compose.onNode(isToggleable()).assertDoesNotExist()
                compose.onNodeWithText("Send selected area and text").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { click ->
                    assertTrue(click())
                    assertNull(imageRequest.error)
                    val session = requireNotNull(imageRequest.sessionId)
                    assertTrue(BrowserPrivacy.isSessionActive(session)); assertTrue(BrowserPrivacy.isGhostSession(session))
                    sessions += session
                }
            } else {
                compose.onNodeWithText("Send to Ask Brave website?").assertDoesNotExist()
                compose.onNodeWithText("Send selected area and text").assertDoesNotExist()
                compose.onNodeWithTag("online-media-consent").assertDoesNotExist()
            }
            // Production BraveCaptureUpload alone presses the genuine Add image control, satisfies its
            // exact chooser with this crop, observes the thumbnail, and presses Ask. No test DOM/mock send.
            var uploadView: android.webkit.WebView? = null
            compose.waitUntil(35_000) {
                if (uploadView == null) compose.runOnUiThread {
                    val views = mutableListOf<android.webkit.WebView>()
                    fun find(view: android.view.View) {
                        if (view is android.webkit.WebView) views += view
                        else if (view is android.view.ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index))
                    }
                    find(compose.activity.window.decorView)
                    views.singleOrNull()?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 && chat.braveWebsite.current(imageRequest) }?.let {
                        uploadView = it
                        reportSyntheticNativeViewport(chat, imageRequest, it, "BeforeUpload")
                    }
                }
                imageRequest.imageSubmitted || imageRequest.error != null || !chat.busy
            }
            compose.runOnUiThread { uploadView?.let { reportSyntheticNativeViewport(chat, imageRequest, it, "AfterUploadAttempt") } }
            if (imageRequest.error != null) runCatching {
                reportSyntheticUploadControls(chat, imageRequest)
            }.onFailure {
                // Diagnostic trouble must not replace the original strict upload oracle below.
                InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                    putString("rippleBraveCaptureControlDiagnostic", "diagnostic-incomplete")
                })
            }
            compose.runOnIdle {
                assertNull("Automatic image upload must not fall back to manual website UI", imageRequest.error)
                assertNull(chat.error)
                assertTrue("The genuine uploader must witness its automatic Ask activation", imageRequest.imageSubmitted)
                if (!askOnline) {
                    assertFalse(chat.progressActivity.contains(BraveWebsiteProgressPhase.REVIEW.message))
                    assertEquals(false, isolated.getSharedPreferences("circle_custom", 0).all[AssistantHelpSettings.ASK_ONLINE_KEY])
                }
                val nativeView = requireNotNull(uploadView) { "The actual upload must use the observed native WebView" }
                assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, nativeView.layoutParams.width)
                assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, nativeView.layoutParams.height)
                assertFalse(imageRequest.manual); assertFalse(imageRequest.automaticPaused)
                assertFalse(requireNotNull(imageRequest.imageUpload).canOffer(AskBraveBrowser.LANDING_URL, AskBraveBrowser.NAME))
                assertEquals("No external photo picker/Activity may be launched", 0, pauses.get())
                assertFalse("The hidden website may not summon the keyboard", requireNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView)).isVisible(WindowInsetsCompat.Type.ime()))
            }
            compose.waitUntil(130_000) { !chat.busy }
            compose.runOnIdle {
                assertNull("Actual website image reasoning must return to Ripple", chat.error)
                assertNull(chat.braveWebsite.pending)
                assertFalse(BrowserPrivacy.isSessionActive(imageRequest.sessionId))
                assertEquals(1, chat.submitted)
                assertEquals(1, chat.messages.count { it.role == "user" })
                val answer = chat.messages.last().also { assertEquals("assistant", it.role) }.text
                assertTrue("Predeclared image oracle requires both color/shape pairs: $answer",
                    Regex("\\bred\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) &&
                    Regex("\\bcircle\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) &&
                    Regex("\\bblue\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) &&
                    Regex("\\bsquare\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer))
                assertFalse(answer.contains("<html", true)); assertFalse(answer.contains("ripple_tool"))
                assertEquals(0, pauses.get())
                assertFalse(requireNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView)).isVisible(WindowInsetsCompat.Type.ime()))
                InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                    putString("rippleBraveCaptureImageScope", "Actual synthetic CTS crop capability/conversation/native host/public Add image chooser/Ask/DOM; no injected transport or test DOM")
                    putBoolean("rippleBraveCaptureImageNoSecondConsent", !askOnline)
                    putBoolean("rippleBraveCaptureImageSubmitted", imageRequest.imageSubmitted)
                    putBoolean("rippleBraveCaptureImageProfileRetired", !BrowserPrivacy.isSessionActive(imageRequest.sessionId))
                    putInt("rippleBraveCaptureImageExternalPauses", pauses.get())
                    putString("rippleBraveCaptureImageAnswer", answer.take(6000))
                })
            }
            compose.onNodeWithTag("chat-message-${chat.messages.last().id}", useUnmergedTree = true).assertExists()
            val reopened = runCatching { isolated.contentResolver.openInputStream(requireNotNull(uploadUri))?.use { it.read() } }
            assertTrue("The temporary crop copy must be deleted after the website turn", reopened.isFailure || reopened.getOrNull() == null)
        } finally {
            compose.runOnUiThread {
                compose.activity.lifecycle.removeObserver(observer)
                captureOwner?.close(); captureOwner = null
            }
            compose.waitForIdle()
            compose.waitUntil(5_000) { request?.sessionId?.let { !BrowserPrivacy.isSessionActive(it) } ?: true }
            request?.sessionId?.let { assertFalse(BrowserPrivacy.isSessionActive(it)) }
            // A pending request proves source->attachment->upload preparation completed.
            // On an earlier failure canceled IO may still read the source: let this tiny fixture be GC'd.
            if (request != null && !crop.isRecycled) crop.recycle()
        }
    }
    /** Native measurements only; never reads page content or changes browser/layout state. */
    private fun reportSyntheticNativeViewport(
        chat: LumoConversation, request: BraveWebsiteBroker.Request,
        view: android.webkit.WebView, phase: String
    ) {
        val parameters = view.layoutParams
        val record = org.json.JSONObject().put("phase", phase)
            .put("layoutParamsClass", parameters?.javaClass?.simpleName ?: "null")
            .put("layoutParamsWidth", parameters?.width ?: org.json.JSONObject.NULL)
            .put("layoutParamsHeight", parameters?.height ?: org.json.JSONObject.NULL)
            .put("measuredWidth", view.measuredWidth).put("measuredHeight", view.measuredHeight)
            .put("width", view.width).put("height", view.height)
            .put("minimumWidth", view.minimumWidth).put("minimumHeight", view.minimumHeight)
            .put("attached", view.isAttachedToWindow).put("shown", view.isShown).put("alpha", view.alpha)
            .put("parentClass", view.parent?.javaClass?.simpleName ?: "null")
            .put("ownedCurrent", chat.braveWebsite.current(request))
            .put("manual", request.manual).put("imageSubmitted", request.imageSubmitted)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveCaptureNativeViewport", record.toString())
        })
    }

    /** Failure-only public paint diagnostic: no form values, content, URLs, cookies or control activation.
     * Revealing this exact paused request is a diagnostic A/B, never image acceptance or a retry.
     */
    private fun reportSyntheticUploadControls(chat: LumoConversation, request: BraveWebsiteBroker.Request) {
        var ownedView: android.webkit.WebView? = null
        var originalDocument: String? = null
        compose.runOnUiThread {
            val views = mutableListOf<android.webkit.WebView>()
            fun find(view: android.view.View) {
                if (view is android.webkit.WebView) views += view
                else if (view is android.view.ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index))
            }
            find(compose.activity.window.decorView)
            if (views.size == 1 && chat.braveWebsite.current(request) && request.error != null &&
                !request.manual && !request.imageSubmitted && request.automaticPaused &&
                views[0].isAttachedToWindow && AskBraveBrowser.uploadPage(views[0].url)) {
                ownedView = views[0]; originalDocument = views[0].url
            }
        }
        val view = ownedView ?: run {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("rippleBraveCaptureControlDiagnostic", "no-exact-paused-owned-webview")
            })
            return
        }
        val script = """
            (()=>{
              const u=new URL(location.href);
              if(u.protocol!=='https:'||u.hostname!=='search.brave.com'||(u.port&&u.port!=='443')||u.username||u.password||!['/ask','/ask/'].includes(u.pathname))return JSON.stringify({scope:'outside-ask'});
              const observed=window.__rippleKnownMetricsTouchV1;
              const touchWitness=observed?Object.fromEntries(['pointerdown','pointerup','touchstart','touchend','click','trusted','untrusted','lastX','lastY'].map(k=>[k,typeof observed[k]==='number'&&Number.isFinite(observed[k])?observed[k]:null])):null;
              const ident=e=>e?{tag:e.tagName,id:(e.id||'').slice(0,80),cls:String(e.className).slice(0,100)}:null;
              const rect=e=>{const r=e.getBoundingClientRect();return [r.left,r.top,r.width,r.height];};
              const cv=(e,auto)=>{try{return typeof e.checkVisibility==='function'?e.checkVisibility({contentVisibilityAuto:auto,opacityProperty:true,visibilityProperty:true}):null;}catch(_){return null;}};
              const style=e=>{const s=getComputedStyle(e);return {...ident(e),rect:rect(e),inert:!!e.inert,hidden:!!e.hidden,pointer:s.pointerEvents,display:s.display,visibility:s.visibility,opacity:s.opacity,contentVisibility:s.contentVisibility,contain:s.contain,transform:s.transform.slice(0,120),clip:s.clip.slice(0,80),clipPath:s.clipPath.slice(0,120),overflow:s.overflow,checkVisible:cv(e,false),checkVisibleAuto:cv(e,true)};};
              const chain=[];for(let p=document.querySelector('button[aria-label="Add image"]');p&&chain.length<16;p=p.parentElement)chain.push(style(p));
              const controls=[...document.querySelectorAll('button[aria-label="Add image"],textarea#tap-input-field[aria-label="Search"],button.tap-input-primary-button[aria-label="Ask"]')].slice(0,4).map(e=>{
                const r=e.getBoundingClientRect(),x=r.left+r.width/2,y=r.top+r.height/2,t=document.elementFromPoint(x,y);
                return {...ident(e),label:e.getAttribute('aria-label'),rect:rect(e),disabled:!!e.disabled,hit:!!t&&(t===e||e.contains(t)),top:ident(t),stack:typeof document.elementsFromPoint==='function'?document.elementsFromPoint(x,y).slice(0,6).map(ident):[]};
              });
              // Evaluate the actual production matcher, once with notice discovery allowed and once suppressed.
              // supplied=false takes no form-value branch; these expressions never click or submit.
              const actualDiscovery=JSON.parse(${BraveCaptureUploadPolicy.discovery(requireNotNull(request.prompt), false)});
              const suppressedDiscovery=JSON.parse(${BraveCaptureUploadPolicy.discovery(requireNotNull(request.prompt), false, true)});
              const policyVisible=e=>{if(!e||!e.isConnected||!e.getClientRects().length||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;for(let p=e;p;p=p.parentElement){const s=getComputedStyle(p);if(s.display==='none'||s.visibility!=='visible'||+s.opacity===0)return false;}return true;};
              const modalSelector='dialog,[role="dialog"],[role="alertdialog"],[aria-modal="true"]';
              const choiceSelector='input,select,textarea,form,[contenteditable]:not([contenteditable="false"]),[role="switch"],[role="checkbox"],[role="radio"],[role="button"]';
              const known='Brave Search uses private usage metrics to estimate overall activity and performance. You can turn off this option in Settings. Learn more.';
              const publicAdd=document.querySelector('button[aria-label="Add image"]'),ar=publicAdd?.getBoundingClientRect();
              const addTop=ar?document.elementFromPoint(ar.left+ar.width/2,ar.top+ar.height/2):null;
              const matchingNotices=[...document.querySelectorAll('div#usage-metrics-notice')].filter(policyVisible);
              const n=document.getElementById('usage-metrics-notice');
              const policy={actualDiscovery,suppressedDiscovery,matchingVisibleNotices:matchingNotices.length,
                genuineFileInputs:[...document.querySelectorAll('input[type="file"].tap-image-input[accept="image/*"]')].filter(e=>!e.disabled&&!e.hasAttribute('capture')).length,
                notice:n?{visible:policyVisible(n),knownText:n.innerText.replace(/\s+/g,' ').trim()===known,coversAddPoint:!!addTop&&n.contains(addTop),modalAncestor:ident(n.closest(modalSelector)),choiceDescendant:ident(n.querySelector(choiceSelector)),
                  buttons:[...n.querySelectorAll('button')].slice(0,3).map(e=>{const r=e.getBoundingClientRect(),top=document.elementFromPoint(r.left+r.width/2,r.top+r.height/2);return {...ident(e),label:(e.getAttribute('aria-label')||'').slice(0,40),role:(e.getAttribute('role')||'').slice(0,40),visible:policyVisible(e),disabled:e.matches(':disabled'),ariaDisabled:e.getAttribute('aria-disabled')==='true',rect:rect(e),hit:!!top&&(top===e||e.contains(top)),top:ident(top)};}),buttonCount:n.querySelectorAll('button').length}:null};
              const notice=n?{present:true,...ident(n),rect:rect(n),publicNoticeText:n.innerText.slice(0,240),checkVisible:cv(n,false),checkVisibleAuto:cv(n,true)}:{present:false};
              const vv=window.visualViewport;
              return JSON.stringify({scope:'synthetic-public-ask-paint',touchWitness,ready:document.readyState,viewport:[innerWidth,innerHeight,vv?.width,vv?.height,vv?.offsetLeft,vv?.offsetTop],scroll:[scrollX,scrollY],documentHidden:document.hidden,hasFocus:document.hasFocus(),chain,controls,notice,policy,protectedPage:!!document.querySelector('iframe[src*="captcha"],iframe[src*="challenge"],form[action*="login"],form[action*="signin"]')});
            })()
        """.trimIndent()
        fun snapshot(phase: String): org.json.JSONObject {
            val result = java.util.concurrent.atomic.AtomicReference<org.json.JSONObject?>()
            compose.runOnUiThread {
                val parents = org.json.JSONArray()
                var parent: android.view.View? = view
                while (parent != null && parents.length() < 12) {
                    val item = parent
                    parents.put(org.json.JSONObject().put("class", item.javaClass.simpleName.take(80))
                        .put("alpha", item.alpha).put("visibility", item.visibility).put("shown", item.isShown)
                        .put("width", item.width).put("height", item.height))
                    parent = item.parent as? android.view.View
                }
                val record = org.json.JSONObject().put("phase", phase).put("attached", view.isAttachedToWindow)
                    .put("windowVisibility", view.windowVisibility).put("hardwareAccelerated", view.isHardwareAccelerated)
                    .put("offscreenPreRaster", view.settings.offscreenPreRaster).put("manual", request.manual)
                    .put("imageSubmitted", request.imageSubmitted).put("automaticPaused", request.automaticPaused)
                    .put("ownedCurrent", chat.braveWebsite.current(request)).put("nativeParents", parents)
                if (!view.isAttachedToWindow || !chat.braveWebsite.current(request) ||
                    view.url != originalDocument || !AskBraveBrowser.uploadPage(view.url)) {
                    result.set(record.put("dom", "ownership-unavailable"))
                } else view.evaluateJavascript(script) { raw ->
                    val parsed = runCatching {
                        require(raw.length <= 24_000)
                        when (val value = org.json.JSONTokener(raw).nextValue()) {
                            is String -> org.json.JSONObject(value)
                            is org.json.JSONObject -> value
                            else -> error("closed diagnostic object required")
                        }
                    }.getOrNull()
                    result.set(record.put("dom", parsed ?: "diagnostic-record-unavailable"))
                }
            }
            compose.waitUntil(5_000) { result.get() != null }
            return requireNotNull(result.get())
        }
        fun emit(phase: String, record: org.json.JSONObject) {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("rippleBraveCapturePaint$phase", record.toString())
            })
        }
        val nativeTrace = java.util.concurrent.atomic.AtomicReference<String?>()
        compose.runOnUiThread { nativeTrace.set(BraveCaptureTouchTrace.snapshot(view)?.toString() ?: "no-native-attribution") }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("rippleBraveCaptureNativeTouch", nativeTrace.get())
        })
        val before = snapshot("hidden-before")
        emit("Before", before)
        // No Close/Add image/Ask gesture, CSS mutation, reload or cookie change. The uploader is paused.
        compose.runOnUiThread { if (chat.braveWebsite.current(request)) chat.braveWebsite.openWebsite(request) }
        compose.waitUntil(5_000) {
            var shown = false
            compose.runOnUiThread { shown = request.manual && view.isAttachedToWindow && view.alpha == 1f && view.isShown }
            shown
        }
        compose.waitForIdle()
        val painted = java.util.concurrent.atomic.AtomicBoolean(false)
        compose.runOnUiThread {
            if (chat.braveWebsite.current(request) && view.url == originalDocument) {
                view.postVisualStateCallback(1L, object : android.webkit.WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) { painted.set(true) }
                })
                view.invalidate()
            }
        }
        compose.waitUntil(5_000) { painted.get() }
        val after = snapshot("manual-reveal-after")
        val oldNotice = before.optJSONObject("dom")?.optJSONObject("notice")
        val newNotice = after.optJSONObject("dom")?.optJSONObject("notice")
        after.put("metricsNoticeStillPresent", newNotice?.optBoolean("present") == true)
        after.put("metricsNoticeTextUnchanged", oldNotice?.optBoolean("present") == true &&
            newNotice?.optBoolean("present") == true &&
            oldNotice?.optString("publicNoticeText") == newNotice?.optString("publicNoticeText"))
        emit("After", after)
        reportSyntheticRootHeight(chat, request, view, originalDocument)
        // Do not returnToChat(): that manual API marks an image submitted. The original error remains
        // and its unchanged assertNull fails; the existing finally retires this synthetic request.
    }

    /** Only after the original upload failure: inspect root height without changing CSS.
     * This never clicks, submits, reloads, or resumes image automation.
     */
    private fun reportSyntheticRootHeight(
        chat: LumoConversation, request: BraveWebsiteBroker.Request,
        view: android.webkit.WebView, originalDocument: String?
    ) {
        val script = """
            (()=>{
              const u=new URL(location.href);
              if(u.protocol!=='https:'||u.hostname!=='search.brave.com'||(u.port&&u.port!=='443')||u.username||u.password||!['/ask','/ask/'].includes(u.pathname))return JSON.stringify({scope:'outside-ask'});
              if(document.querySelector('iframe[src*="captcha"],iframe[src*="challenge"],form[action*="login"],form[action*="signin"]'))return JSON.stringify({scope:'protected-page'});
              const html=document.documentElement,body=document.body,add=document.querySelector('button[aria-label="Add image"]');
              if(!html||!body||!add)return JSON.stringify({scope:'missing-public-roots'});
              const roots=[html,body,document.getElementById('main'),document.querySelector('main'),document.querySelector('.ask-center-scroller'),document.querySelector('.ask-center')].filter(Boolean);
              const ident=e=>e?{tag:e.tagName,id:(e.id||'').slice(0,80),cls:String(e.className).slice(0,100)}:null;
              const rect=e=>{const r=e.getBoundingClientRect();return [r.left,r.top,r.width,r.height];};
              const keys=['height','min-height','max-height','block-size','min-block-size','max-block-size','box-sizing','position','display','overflow','flex','flex-basis'];
              const declarations=s=>{const out={};for(const k of keys){const v=s.getPropertyValue(k);if(v)out[k]=v.slice(0,160);}return out;};
              const variableNames=new Set(['--vh','--dvh','--svh','--lvh','--app-height','--window-height','--viewport-height','--screen-height','--visual-viewport-height','--inner-height']);
              const styles=roots.map(e=>{const c=getComputedStyle(e);for(let i=0;i<c.length&&i<2048;i++){const k=c.item(i);if(k.startsWith('--')&&/(?:^|[-_])(vh|dvh|svh|lvh|height|viewport)(?:$|[-_])/.test(k)&&variableNames.size<24)variableNames.add(k);}return {element:ident(e),rect:rect(e),client:[e.clientWidth,e.clientHeight],offset:[e.offsetWidth,e.offsetHeight],scroll:[e.scrollWidth,e.scrollHeight],computed:declarations(c),inline:declarations(e.style),inlineStylePresent:e.hasAttribute('style')};});
              const variables=roots.map(e=>{const c=getComputedStyle(e),v={};for(const k of variableNames){const s=c.getPropertyValue(k).trim();if(s&&s.length<=80&&/^[0-9. +*/()%a-z-]+$/i.test(s))v[k]=s;}return {element:ident(e),values:v};});
              let visited=0,inaccessible=0,truncated=false;const matched=[];
              const walk=(rules,depth)=>{if(depth>8)return;for(const r of rules){if(++visited>8000){truncated=true;return;}if(r.style&&r.selectorText){let hit=[];try{hit=roots.map((e,i)=>e.matches(r.selectorText)?i:-1).filter(i=>i>=0);}catch(_){}if(hit.length){const d=declarations(r.style);for(let i=0;i<r.style.length;i++){const k=r.style.item(i);if(variableNames.has(k))d[k]=r.style.getPropertyValue(k).slice(0,160);}if(Object.keys(d).length&&matched.length<18)matched.push({roots:hit,selector:r.selectorText.slice(0,180),declarations:d});}}
                if(r.cssRules){let active=true;try{if(r.media)active=matchMedia(r.conditionText).matches;else if(r.constructor.name==='CSSSupportsRule')active=CSS.supports(r.conditionText);}catch(_){active=false;}if(active)walk(r.cssRules,depth+1);}if(truncated)return;}};
              for(const s of [...document.styleSheets].slice(0,40)){try{walk(s.cssRules,0);}catch(_){inaccessible++;}if(truncated)break;}
              const controls=()=>[...document.querySelectorAll('button[aria-label="Add image"],textarea#tap-input-field[aria-label="Search"],button.tap-input-primary-button[aria-label="Ask"]')].slice(0,4).map(e=>{const r=e.getBoundingClientRect(),t=document.elementFromPoint(r.left+r.width/2,r.top+r.height/2);return {...ident(e),rect:rect(e),hit:!!t&&(t===e||e.contains(t)),top:ident(t)};});
              const geometry=()=>({roots:roots.map(e=>({element:ident(e),rect:rect(e),height:getComputedStyle(e).height})),controls:controls()});
              const result={scope:'synthetic-public-ask-root-height',before:{window:[innerWidth,innerHeight,outerWidth,outerHeight,screen.width,screen.height,screen.availWidth,screen.availHeight],visualViewport:window.visualViewport?[visualViewport.width,visualViewport.height,visualViewport.scale]:null,compatMode:document.compatMode,viewportMeta:[...document.querySelectorAll('meta[name="viewport"]')].slice(0,2).map(e=>(e.content||'').slice(0,240)),styles,variables,matched,cssRulesVisited:visited,cssRulesInaccessible:inaccessible,cssRulesTruncated:truncated,controls:controls()},override:null,restored:null};
              const savedHtml=html.getAttribute('style'),savedBody=body.getAttribute('style');
              // The native viewport correction is under test; this diagnostic performs no CSS mutation.
              result.override={applied:false,reason:'native-viewport-only-no-css-mutation'};
              result.restored={inlineExact:html.getAttribute('style')===savedHtml&&body.getAttribute('style')===savedBody,...geometry()};
              return JSON.stringify(result);
            })()
        """.trimIndent()
        val result = java.util.concurrent.atomic.AtomicReference<org.json.JSONObject?>()
        compose.runOnUiThread {
            if (!view.isAttachedToWindow || !request.manual || !request.automaticPaused ||
                request.imageSubmitted || request.error == null || !chat.braveWebsite.current(request) ||
                view.url != originalDocument || !AskBraveBrowser.uploadPage(view.url)) {
                result.set(org.json.JSONObject().put("scope", "ownership-unavailable"))
            } else view.evaluateJavascript(script) { raw ->
                result.set(runCatching {
                    require(raw.length <= 48_000)
                    when (val value = org.json.JSONTokener(raw).nextValue()) {
                        is String -> org.json.JSONObject(value)
                        is org.json.JSONObject -> value
                        else -> error("closed diagnostic object required")
                    }
                }.getOrElse { org.json.JSONObject().put("scope", "height-record-unavailable") })
            }
        }
        compose.waitUntil(5_000) { result.get() != null }
        val record = requireNotNull(result.get())
        for (phase in listOf("before", "override", "restored")) {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("rippleBraveCaptureHeight" + phase.replaceFirstChar { it.uppercase() },
                    org.json.JSONObject().put("scope", record.optString("scope"))
                        .put("phase", phase).put("data", record.optJSONObject(phase) ?: org.json.JSONObject()).toString())
            })
        }
    }

    private companion object {
        const val FIRST_QUESTION = "What is the capital of France? Answer with the city only."
        val CONTINUITY_TURNS = listOf(
            "For this chat, my project is Cedar and my meeting is Tuesday at 3 PM.",
            "The project color is teal. Keep the earlier details for this conversation.",
            "What is the project name, color, and meeting time?")
    }
}
