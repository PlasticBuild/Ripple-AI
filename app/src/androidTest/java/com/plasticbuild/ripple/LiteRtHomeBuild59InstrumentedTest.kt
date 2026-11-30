package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Home conversation pipeline and rendered chat; only synthetic inputs and isolated history. */
@RunWith(AndroidJUnit4::class)
class LiteRtHomeBuild59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun homeNpuAnswersStreamsRecallsAndRecoversAfterStop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("b59LiteRtHome") == "qa59-explicit")
        val app = instrumentation.targetContext.applicationContext
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertTrue(BuildConfig.DEBUG && BuildConfig.VERSION_CODE == 135)
        assertTrue("arm64-v8a" in Build.SUPPORTED_ABIS && Build.HARDWARE !in setOf("ranchu", "goldfish"))
        assertFalse(ModelDownloadWork.hasWork())
        val profile = LocalModelCatalog.liteRtGemma4Sm8750
        val files = requireNotNull(LocalModelManager.installedModel(app, profile.id))
        val original = app.getSharedPreferences("circle_custom", 0)
        val before = original.all.toMap()
        assertTrue(before["local_ai_stopped"] in listOf(null, false))
        val ownedKeys = setOf("rust_inference_backend", "npu_provider", "local_ai_automatic_model", "local_ai_fusion", "local_ai_stopped")
        val prefix = "litert59-home-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val isolated = object : ContextWrapper(compose.activity) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val owned = prefix + name
                synchronized(names) { names += owned }
                return app.getSharedPreferences(owned, mode)
            }
        }
        val prefs = isolated.getSharedPreferences("circle_custom", 0)
        var shown by mutableStateOf<LumoConversation?>(null)
        var chat: LumoConversation? = null
        val report = JSONObject().put("syntheticOnly", true).put("bodyPassed", false)
        val turns = JSONArray(); report.put("turns", turns)
        var primary: Throwable? = null
        fun release() = runBlocking {
            withTimeout(15_000) { LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { Unit } }
        }
        fun newChat() {
            compose.runOnUiThread {
                chat?.close()
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL, initiallyNoLearning = true)
                shown = chat
            }
        }
        fun turn(name: String, question: String): String {
            val current = requireNotNull(chat)
            var start = 0L; var first = -1L; var sample = ""
            compose.runOnIdle { start = SystemClock.elapsedRealtime(); assertTrue(current.send(question)) }
            compose.waitUntil(90_000) {
                if (current.busy && current.streaming.isNotBlank() && first < 0) {
                    first = SystemClock.elapsedRealtime() - start; sample = current.streaming.take(160)
                }
                !current.busy
            }
            var answer = ""; var error: String? = null
            compose.runOnIdle {
                answer = current.messages.lastOrNull()?.takeIf { it.role == "assistant" }?.text.orEmpty()
                error = current.error
            }
            turns.put(JSONObject().put("name", name).put("question", question).put("firstVisibleStreamMs", first)
                .put("streamSample", sample).put("terminalMs", SystemClock.elapsedRealtime() - start)
                .put("answer", answer).put("error", error ?: JSONObject.NULL))
            assertNull("Real Home response must succeed", error)
            assertTrue(answer.isNotBlank())
            return answer.trim().trimEnd('.')
        }
        try {
            // Runtime captures these app-level choices; all conversation/history preferences stay isolated.
            assertTrue(original.edit().putString("rust_inference_backend", "QUALCOMM_NPU").putString("npu_provider", "LITERT_LM")
                .putBoolean("local_ai_automatic_model", false).putBoolean("local_ai_fusion", false).commit())
            assertTrue(prefs.edit().putString("local_ai_model_profile", profile.id).putBoolean("local_ai_automatic_model", false)
                .putBoolean("local_ai_fusion", false).putString("rust_inference_backend", "QUALCOMM_NPU").putString("npu_provider", "LITERT_LM")
                .putBoolean("chat_history_saving", false).putBoolean("user_memory_enabled", false).putBoolean("user_memory_auto", false)
                .putBoolean(WorkspaceStore.ENABLED_KEY, false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
                .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
                .putBoolean(BackgroundResponseSettings.KEY, false).putBoolean(LocalAnswerStreaming.KEY, true)
                .putBoolean(MultiRequestPlanPreferences.KEY, false).commit())
            LocalVisionRuntime.initialize(app)
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme(colorScheme = darkColorScheme()) { Surface(Modifier.fillMaxSize()) {
                        shown?.let { conversation -> key(conversation) {
                            LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true,
                                conversationOverride = conversation, voiceActive = false, hostBraveWebsite = false)
                        } }
                    } }
                }
            }
            newChat()
            val apple = turn("apple", "How do you eat an apple?")
            assertTrue(apple.split(Regex("\\s+")).map { it.lowercase() }.distinct().size >= 8)
            assertFalse(apple.contains("dish soap", true))
            assertTrue(apple.codePointCount(0, apple.length) <= LocalReplyLimitPreferences.DEFAULT_LIMIT)
            assertEquals(profile.id, LocalModelManager.lastUsedModel.value?.profile?.id)
            newChat()
            turn("remember", "My test parcel code is CEDAR-714, its destination is Boise, its budget is 510 and its label is amber. Reply only STORED.")
            val recall = "Return my parcel fields only as code|city|budget|color."
            assertEquals("CEDAR-714|Boise|510|amber", turn("recall", recall))
            val current = requireNotNull(chat)
            compose.runOnIdle { assertTrue(current.send("Count from 1 to 400, one number per line, without skipping any number.")) }
            compose.waitUntil(90_000) { current.streaming.isNotBlank() || !current.busy }
            compose.runOnIdle { assertTrue("Stop must interrupt a streaming reply", current.busy); current.stop() }
            release()
            assertEquals("CEDAR-714|Boise|510|amber", turn("recallAfterStop", recall))
            assertTrue("At least one completed answer must visibly stream", (0 until turns.length()).any { turns.getJSONObject(it).getLong("firstVisibleStreamMs") >= 0 })
            report.put("bodyPassed", true)
        } catch (failure: Throwable) {
            primary = failure; report.put("failure", failure.toString()); throw failure
        } finally {
            var cleanup: Throwable? = null
            try { compose.runOnUiThread { chat?.close(); shown = null }; release() } catch (failure: Throwable) { cleanup = failure }
            try {
                val after = original.all.toMap()
                assertEquals("Unrelated QA preferences must remain unchanged", before - ownedKeys, after - ownedKeys)
                val edit = original.edit()
                for (key in ownedKeys) when (val value = before[key]) {
                    null -> edit.remove(key)
                    is String -> edit.putString(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    else -> error("Unexpected original preference type")
                }
                assertTrue(edit.commit()); assertEquals(before, original.all.toMap())
                synchronized(names) { names.toList() }.forEach { assertTrue(it.startsWith(prefix)); app.deleteSharedPreferences(it) }
                assertFalse(File("/proc/self/maps").readText().contains("liblitertlm_jni.so"))
                report.put("preferencesRestored", true)
            } catch (failure: Throwable) { cleanup = failure }
            instrumentation.sendStatus(2, Bundle().apply { putString("ripple59LiteRtHome", report.toString()) })
            cleanup?.let { if (primary != null) primary.addSuppressed(it) else throw it }
        }
    }
}
