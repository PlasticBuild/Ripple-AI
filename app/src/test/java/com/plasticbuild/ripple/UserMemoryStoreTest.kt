package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class UserMemoryStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun clear() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        UserMemoryStore.setEnabled(app, true); UserMemoryStore.setAutoLearn(app, true)
        java.io.File(app.noBackupFilesDir, "user-memory.json").delete()
        UserMemoryStore.refresh(app)
    }
    private fun chat(vararg messages: LumoMessage) = StoredLumoChat(UUID.randomUUID().toString(), "Test", 1, 2, messages.toList())

    @Test fun onlyExactQuotesFromKnownUserMessagesAreAccepted() {
        val source = mapOf("u1" to "I prefer short answers. My name is Atilla.")
        val response = """{"memories":[{"id":"u1","quote":"I prefer short answers."},{"id":"u1","quote":"I prefer long answers."},{"id":"assistant","quote":"My name is Atilla."}]}"""
        assertEquals(listOf("I prefer short answers."), UserMemoryStore.verifiedQuotes(response, source))
    }
    @Test fun hiddenScreenPromptsAndAssistantClaimsAreNotLearningCandidates() = runBlocking {
        var calls = 0
        val history = chat(LumoMessage("user", "A hidden screenshot-analysis instruction", displayText = null), LumoMessage("assistant", "The user is a doctor."))
        assertEquals(0, UserMemoryStore.learn(app, history) { _, _ -> calls++; "" })
        assertEquals(0, calls)
    }
    @Test fun learningStoresVerbatimNotesAndDoesNotRelearnClearedMessages() = runBlocking {
        val message = LumoMessage("user", "I prefer concise replies and metric units.")
        val history = chat(message)
        val answer = """{"memories":[{"id":"${message.id}","quote":"I prefer concise replies and metric units."}]}"""
        assertEquals(1, UserMemoryStore.learn(app, history) { _, _ -> answer })
        assertTrue(UserMemoryStore.document.value.contains(message.text))
        UserMemoryStore.save(app, "")
        assertEquals(0, UserMemoryStore.learn(app, history) { _, _ -> error("Already processed") })
        assertEquals("", UserMemoryStore.document.value)
    }
    @Test fun manualEditWinsOverInFlightLearning() = runBlocking {
        val message = LumoMessage("user", "I prefer concise answers.")
        assertEquals(0, UserMemoryStore.learn(app, chat(message)) { _, _ ->
            UserMemoryStore.save(app, "Use detailed answers for technical work.")
            """{"memories":[{"id":"${message.id}","quote":"I prefer concise answers."}]}"""
        })
        assertEquals("Use detailed answers for technical work.", UserMemoryStore.document.value)
    }
    @Test fun clearingAlreadyEmptyMemoryStillCancelsOlderLearningResult() = runBlocking {
        val message = LumoMessage("user", "I prefer concise answers.")
        assertEquals("", UserMemoryStore.document.value)
        assertEquals(0, UserMemoryStore.learn(app, chat(message)) { _, _ ->
            UserMemoryStore.save(app, "")
            """{"memories":[{"id":"${message.id}","quote":"I prefer concise answers."}]}"""
        })
        assertEquals("", UserMemoryStore.document.value)
        UserMemoryStore.refresh(app)
        assertEquals("", UserMemoryStore.document.value)
    }
    @Test fun disablingMemoryStopsPersonalizationAndAutomaticLearning() = runBlocking {
        UserMemoryStore.save(app, "My preferred name is Atilla.")
        UserMemoryStore.setEnabled(app, false)
        assertEquals("", UserMemoryStore.prompt(app, "Hello", 2200))
        assertEquals(0, UserMemoryStore.learn(app, chat(LumoMessage("user", "I enjoy hiking on weekends."))) { _, _ -> error("Disabled") })
    }
    @Test fun contextIsBoundedAndPrioritizesRelevantNotes() {
        val notes = (1..70).joinToString("\n") { "- I like item number $it for daily work." } + "\n- My favorite hiking place is a forest."
        val selected = UserMemoryStore.selectContext(notes, "Suggest hiking ideas", 160)
        assertTrue(selected.length <= 160)
        assertTrue(selected.contains("favorite hiking place"))
    }

    @Test fun learningAndSharingAreIndependentForEachProvider() = runBlocking {
        UserMemoryStore.save(app, "I prefer metric measurements.")
        UserMemoryStore.setSharing(app, ChatProvider.LUMO, false)
        assertEquals("", UserMemoryStore.prompt(app, "units", 2200, ChatProvider.LUMO))
        assertTrue(UserMemoryStore.prompt(app, "units", 2200, ChatProvider.LOCAL).contains("metric"))
        UserMemoryStore.setLearning(app, ChatProvider.LOCAL, false)
        val history = chat(LumoMessage("user", "I like hiking on weekends.")).copy(provider = "local")
        assertEquals(0, UserMemoryStore.learn(app, history) { _, _ -> error("Learning disabled for local chats") })
        assertTrue(UserMemoryStore.learnsFrom(app, ChatProvider.LUMO))
    }

    @Test fun separateDocumentsDoNotLeakAcrossProvidersAndCanBeCombined() = runBlocking {
        UserMemoryStore.setUnified(app, false)
        UserMemoryStore.save(app, "Local-only note about hiking.", ChatProvider.LOCAL)
        UserMemoryStore.save(app, "Online-only note about cooking.", ChatProvider.LUMO)
        val local = UserMemoryStore.prompt(app, "preferences", 2200, ChatProvider.LOCAL)
        val online = UserMemoryStore.prompt(app, "preferences", 2200, ChatProvider.LUMO)
        assertTrue(local.contains("hiking")); assertFalse(local.contains("cooking"))
        assertTrue(online.contains("cooking")); assertFalse(online.contains("hiking"))
        UserMemoryStore.setUnified(app, true)
        assertTrue(UserMemoryStore.prompt(app, "preferences", 2200, ChatProvider.LUMO).contains("hiking"))
        assertTrue(UserMemoryStore.prompt(app, "preferences", 2200, ChatProvider.LOCAL).contains("cooking"))
    }

    @Test fun retentionUsesTheLearningSourceEvenInAUnifiedDocument() = runBlocking {
        val old = System.currentTimeMillis() - 40L * 86_400_000
        val notes = org.json.JSONArray()
            .put(org.json.JSONObject().put("text", "Old local note").put("source", "local").put("bank", "shared").put("at", old))
            .put(org.json.JSONObject().put("text", "Old online note").put("source", "lumo").put("bank", "shared").put("at", old))
            .put(org.json.JSONObject().put("text", "My manual note").put("source", "manual").put("bank", "shared").put("at", old))
        java.io.File(app.noBackupFilesDir, "user-memory.json").writeText(org.json.JSONObject().put("version", 2).put("unified", true).put("notes", notes).put("seen", org.json.JSONArray()).toString())
        UserMemoryStore.setRetentionDays(app, ChatProvider.LUMO, 90)
        assertFalse(UserMemoryStore.document.value.contains("Old local note"))
        assertTrue(UserMemoryStore.document.value.contains("Old online note"))
        assertTrue(UserMemoryStore.document.value.contains("My manual note"))
    }
}
