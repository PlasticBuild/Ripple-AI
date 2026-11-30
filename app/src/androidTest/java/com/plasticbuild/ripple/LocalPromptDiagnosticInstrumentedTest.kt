package com.plasticbuild.ripple

import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opt-in synthetic native observation, separate from strong production UI acceptance tests. */
@RunWith(AndroidJUnit4::class)
class LocalPromptDiagnosticInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val cases = JSONArray()
    private val report = JSONObject().put("syntheticOnly", true).put("fakeCompletion", false)
        .put("realNative", true).put("productionUiAcceptance", false)
        .put("networkRequests", false).put("modelDownloads", false)
        .put("outputTokenLimit", OUTPUT_TOKENS).put("totalBudgetMs", TOTAL_BUDGET_MS)
        .put("cases", cases)

    private data class Case(val name: String, val question: String, val system: String,
        val reminder: String, val expected: String, val precedingCase: String? = null)

    private fun save() {
        val directory = File(app.filesDir, "validation").apply { mkdirs() }
        File(directory, "ripple125-prompt-diagnostic.json").writeText(report.toString(2))
    }

    private fun overrides(): JSONObject = JSONObject().apply {
        listOf(AssistantPromptContext.GENERAL, AssistantPromptContext.CHAT, AssistantPromptContext.VOICE)
            .forEach { scope ->
                put("${scope.key}Shared", AssistantPromptSettings.hasOverride(app, scope))
                put("${scope.key}Local", AssistantPromptSettings.hasOverride(app, scope, ChatProvider.LOCAL))
            }
    }

    @Test(timeout = 180_000) fun compareMinimalHomeAndVoiceNativeInputs(): Unit = runBlocking {
        assumeTrue("Run only on the exclusive synthetic emulator with explicit opt-in",
            InstrumentationRegistry.getArguments().getString("localPromptDiagnostic") == "synthetic")
        val start = SystemClock.elapsedRealtime()
        val deadline = start + TOTAL_BUDGET_MS
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val stoppedPresent = prefs.contains("local_ai_stopped")
        val stopped = prefs.getBoolean("local_ai_stopped", false)
        var scenario: ActivityScenario<ComponentActivity>? = null
        report.put("startedAtMillis", System.currentTimeMillis()).put("hasOverride", overrides())
        save()
        try {
            withTimeout(TOTAL_BUDGET_MS) {
                // This reads the existing verified installation manifest and file lengths;
                // never repair/install packs or change the selected model/Fusion setting.
                val files = requireNotNull(LocalModelManager.installedModel(app, "quality")) {
                    "Quality must already be installed; this diagnostic never downloads models"
                }
                report.put("model", LocalModelCatalog.quality.modelName)
                    .put("modelRevision", LocalModelCatalog.quality.revision)
                instrumentation.runOnMainSync { LocalVisionRuntime.initialize(app) }
                scenario = ActivityScenario.launch(Intent(app, ComponentActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
                scenario!!.onActivity { host ->
                    host.setContentView(TextView(host).apply {
                        text = "Local AI prompt diagnostic\nSynthetic text only; no uploads"
                        setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(24, 27, 34))
                        textSize = 20f; setPadding(24, 48, 24, 24)
                    })
                }
                ProviderRegistry.refresh(app) // Current metadata only; no credentials/network.
                val home = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL,
                    homeChat = true, assistantMode = false)
                val voice = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL,
                    homeChat = true, assistantMode = true)
                val planned = listOf(
                    Case("minimal-codeword", CODEWORD, MINIMAL_PROMPT, "", "pineapple"),
                    Case("production-home-codeword", CODEWORD, home, LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, CODEWORD), "pineapple"),
                    Case("minimal-arithmetic", ARITHMETIC, MINIMAL_PROMPT, "", "42"),
                    Case("production-voice-arithmetic", ARITHMETIC, voice, LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, ARITHMETIC), "42"),
                    Case("default-general-only-codeword", CODEWORD,
                        AssistantPromptSettings.default(AssistantPromptContext.GENERAL), "", "pineapple"),
                    Case("minimal-positive-chat-codeword", CODEWORD,
                        "$MINIMAL_PROMPT\n\nUse the supplied conversation history to answer the latest user message.",
                        "", "pineapple"),
                    // Reuse the genuine first native reply, never a fabricated
                    // assistant acknowledgment, to isolate supplied-history recall.
                    Case("minimal-codeword-recall", "What was my test codeword? Answer with the word only.",
                        MINIMAL_PROMPT, "", "pineapple", precedingCase = "minimal-codeword"),
                )
                report.put("plannedCases", planned.size).put("hasOverride", overrides())
                    .put("perCaseBudgetMs", PER_CASE_BUDGET_MS)
                save()
                val actualReplies = mutableMapOf<String, String>()
                ChatHistoryOptimizer.foregroundRequest {
                    planned.forEach { case ->
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        if (remaining <= 0L) throw CancellationException("Diagnostic total budget exhausted")
                        val row = JSONObject().put("name", case.name).put("question", case.question)
                            .put("systemPrompt", case.system).put("turnReminder", case.reminder)
                            .put("hasOverride", overrides()).put("expectedAnswer", case.expected)
                            .put("expectedAnswerMatched", false).put("refusal", false)
                            .put("reply", JSONObject.NULL).put("error", JSONObject.NULL)
                            .put("timedOut", false).put("precedingCase", case.precedingCase ?: JSONObject.NULL)
                        cases.put(row)
                        val partial = StringBuilder()
                        val caseStart = SystemClock.elapsedRealtime()
                        save()
                        try {
                            val answer = withTimeout(minOf(PER_CASE_BUDGET_MS, remaining)) {
                                val history = case.precedingCase?.let { priorName ->
                                    val prior = planned.first { it.name == priorName }
                                    val actualReply = requireNotNull(actualReplies[priorName]) {
                                        "Actual preceding native reply was unavailable; no assistant history was fabricated"
                                    }
                                    listOf(LumoMessage("user", prior.question), LumoMessage("assistant", actualReply),
                                        LumoMessage("user", case.question))
                                } ?: listOf(LumoMessage("user", case.question))
                                val input = LocalChatInput.messages(history, case.system, case.reminder)
                                row.put("nativeMessages", JSONArray().apply { input.forEach { message ->
                                    put(JSONObject().put("role", message.role).put("text", message.text)
                                        .put("imageCount", message.images.size))
                                } })
                                save()
                                LocalVisionRuntime.userRequest(app) {
                                    LocalVisionRuntime.generate(files.modelPath, files.projectorPath,
                                        case.system, input, maxOutputTokens = OUTPUT_TOKENS) { partial.append(it) }
                                }
                            }
                            actualReplies[case.name] = answer
                            val refusal = REFUSAL.containsMatchIn(answer)
                            val matched = !refusal && if (case.expected == "42")
                                ARITHMETIC_ANSWER.containsMatchIn(answer)
                            else Regex("\\bpineapple\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer)
                            row.put("reply", answer).put("refusal", refusal)
                                .put("expectedAnswerMatched", matched)
                        } catch (timeout: TimeoutCancellationException) {
                            row.put("timedOut", true).put("error", "Native request reached its time budget")
                        } catch (cancelled: CancellationException) {
                            row.put("error", cancelled.message ?: "Native request cancelled")
                            throw cancelled
                        } catch (failure: Exception) {
                            row.put("error", failure.message ?: failure.javaClass.simpleName)
                        } finally {
                            row.put("elapsedMs", SystemClock.elapsedRealtime() - caseStart)
                                .put("partialReply", partial.toString())
                            report.put("elapsedMs", SystemClock.elapsedRealtime() - start)
                            save()
                        }
                    }
                }
            }
            // Replies are measurements, not acceptance assertions. FullUsage retains
            // its independent real UI/codeword/arithmetic correctness requirements.
            assertEquals("Every planned comparison must be attempted within the budget", EXPECTED_CASES, cases.length())
        } catch (failure: Throwable) {
            report.put("diagnosticError", failure.message ?: failure.javaClass.simpleName)
            throw failure
        } finally {
            LocalVisionRuntime.cancel()
            if (stopped) LocalVisionRuntime.stop(app) else LocalVisionRuntime.release()
            scenario?.close()
            // Explicit native requests update Stop. Restore only that owned setting;
            // no provider, prompt, model selection, history or gallery data changes.
            prefs.edit().apply {
                if (stoppedPresent) putBoolean("local_ai_stopped", stopped) else remove("local_ai_stopped")
            }.commit()
            report.put("elapsedMs", SystemClock.elapsedRealtime() - start)
                .put("attemptedCases", cases.length())
            save()
        }
    }

    private companion object {
        const val TOTAL_BUDGET_MS = 175_000L
        const val PER_CASE_BUDGET_MS = 23_000L
        const val EXPECTED_CASES = 7
        const val OUTPUT_TOKENS = 64
        const val MINIMAL_PROMPT = "Answer briefly and accurately."
        const val CODEWORD = "Remember my test codeword: pineapple. Reply briefly."
        const val ARITHMETIC = "What is six times seven? Answer briefly."
        val REFUSAL = Regex("\\b(?:cannot|can't|unable|refuse|inappropriate|safety guidelines?)\\b", RegexOption.IGNORE_CASE)
        val ARITHMETIC_ANSWER = Regex("\\b42\\b|\\bforty[ -]two\\b", RegexOption.IGNORE_CASE)
    }
}
