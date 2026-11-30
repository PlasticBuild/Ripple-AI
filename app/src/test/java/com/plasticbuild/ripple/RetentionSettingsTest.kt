package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.SnapshotStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class RetentionSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val day = 86_400_000L
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatHistoryStore.deleteAll(app)
        File(app.noBackupFilesDir, "user-memory.json").delete()
        UserMemoryStore.refresh(app)
    }
    private fun chat(age: Int = 0, provider: String = "lumo") = (System.currentTimeMillis() - age * day).let { at ->
        StoredLumoChat(UUID.randomUUID().toString(), "History", at - 1000L, at,
            listOf(LumoMessage("user", "I prefer concise replies and metric units.")), provider = provider)
    }
    private fun memoryNotes(vararg notes: Triple<String, String, Int>) {
        val values = JSONArray()
        notes.forEach { (text, source, age) -> values.put(JSONObject().put("text", text).put("source", source)
            .put("bank", "shared").put("at", System.currentTimeMillis() - age * day)) }
        File(app.noBackupFilesDir, "user-memory.json").writeText(JSONObject().put("version", 2).put("unified", true)
            .put("notes", values).put("seen", JSONArray()).toString())
    }

    @Test fun sliderStopsExactlyMatchSnapshotsAndOffIsDistinctFromLegacyForever() {
        assertEquals(SnapshotStore.RETENTION_OPTIONS, RetentionChoices.days)
        assertEquals(listOf(-1) + (1..15).toList() + listOf(20, 30, 45, 60, 90, 0), RetentionChoices.stops)
        assertEquals("Saving off", RetentionChoices.label(-1))
        assertEquals("Keeps for ∞", RetentionChoices.label(0))
        assertEquals("Keeps for 1 day", RetentionChoices.label(1))
        assertEquals("Keeps for 30 days", RetentionChoices.label(30))
        assertEquals(20, RetentionChoices.normalize(16))
        assertEquals(90, RetentionChoices.normalize(87))
        assertFalse(RetentionChoices.validDays(16))
    }

    @Test fun chatAndMemoryAcceptEverySliderDayAndClampLegacyOversizedValuesSafely(): Unit = runBlocking {
        listOf(1, 2, 13, 15, 20, 30, 45, 60, 90, 0).forEach { days ->
            ChatHistoryStore.setRetentionDays(app, days).join()
            UserMemoryStore.setRetentionDays(app, ChatProvider.LOCAL, days)
            ProviderPolicy.setHistoryRetentionDays(app, "lumo", days)
            assertEquals(days, ChatHistoryStore.retentionDays(app))
            assertEquals(days, UserMemoryStore.retentionDays(app, ChatProvider.LOCAL))
            assertEquals(days, ProviderPolicy.historyRetentionDays(app, "lumo"))
        }
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 365)
            .putInt("user_memory_days_local", 365).putInt("provider_history_days_lumo", 365).commit()
        assertEquals(90, ChatHistoryStore.retentionDays(app))
        assertEquals(90, UserMemoryStore.retentionDays(app, ChatProvider.LOCAL))
        assertEquals(90, ProviderPolicy.historyRetentionDays(app, "lumo"))
        assertThrows(IllegalArgumentException::class.java) { ChatHistoryStore.setRetentionDays(app, 91) }
        assertThrows(IllegalArgumentException::class.java) { ChatHistoryStore.setRetentionDays(app, -1) }
    }

    @Test fun customChatDayLimitExpiresByLastUpdateNotCreation() = runBlocking {
        ChatHistoryStore.setRetentionDays(app, 0).join()
        val expired = chat(21)
        val kept = chat(19).copy(createdAt = System.currentTimeMillis() - 200 * day)
        ChatHistoryStore.save(app, expired); ChatHistoryStore.save(app, kept)
        ChatHistoryStore.setRetentionDays(app, 20).join()
        assertNull(ChatHistoryStore.load(app, expired.id))
        assertNotNull(ChatHistoryStore.load(app, kept.id))
    }

    @Test fun turningChatSavingOffKeepsPriorRecordsAndBlocksNewAndUpdatedChatWrites() = runBlocking {
        val existing = chat()
        ChatHistoryStore.save(app, existing)
        val fresh = chat()
        ChatHistoryStore.setSavingEnabled(app, false)
        ChatHistoryStore.save(app, existing.copy(updatedAt = existing.updatedAt + 1L, draft = "Do not persist"))
        ChatHistoryStore.save(app, fresh)
        assertEquals("", ChatHistoryStore.load(app, existing.id)!!.draft)
        assertNull(ChatHistoryStore.load(app, fresh.id))
        assertEquals(30, ChatHistoryStore.retentionDays(app))
        ChatHistoryStore.setSavingEnabled(app, true)
        ChatHistoryStore.save(app, fresh)
        assertNotNull(ChatHistoryStore.load(app, fresh.id))
    }

    @Test fun providerOverridesCanRemainIndependentOfDefaultSavingAndRetention() = runBlocking {
        ChatHistoryStore.setSavingEnabled(app, false)
        ProviderPolicy.setHistoryEnabled(app, "lumo", true)
        ProviderPolicy.setHistoryRetentionDays(app, "lumo", 0)
        val lumo = chat(120)
        val local = chat(provider = "local")
        ChatHistoryStore.save(app, lumo); ChatHistoryStore.save(app, local)
        assertNotNull(ChatHistoryStore.load(app, lumo.id))
        assertNull(ChatHistoryStore.load(app, local.id))
        assertFalse(ProviderPolicy.historyUsesDefault(app, "lumo"))
        ProviderPolicy.setHistoryRetentionDays(app, "lumo", -1)
        assertTrue(ProviderPolicy.historyUsesDefault(app, "lumo"))
        assertFalse(ProviderPolicy.historyEnabled(app, "lumo"))
        assertEquals(30, ProviderPolicy.historyRetentionDays(app, "lumo"))
    }

    @Test fun foreverRemainsForeverWhenSavingIsPaused() = runBlocking {
        ChatHistoryStore.setRetentionDays(app, 0).join()
        val old = chat(365)
        ChatHistoryStore.save(app, old)
        ChatHistoryStore.setSavingEnabled(app, false)
        ChatHistoryStore.refresh(app)
        assertNotNull(ChatHistoryStore.load(app, old.id))
        assertEquals(0, ChatHistoryStore.retentionDays(app))
    }

    @Test fun memoryDaysUseOriginalLearningSourceAndNeverExpireManuallyWrittenNotes() = runBlocking {
        UserMemoryStore.setRetentionDays(app, ChatProvider.LOCAL, 13)
        UserMemoryStore.setRetentionDays(app, ChatProvider.LUMO, 0)
        memoryNotes(Triple("Expired local fact", "local", 14), Triple("Recent local fact", "local", 12),
            Triple("Old Lumo fact", "lumo", 200), Triple("Manual preference", "manual", 200))
        UserMemoryStore.refresh(app)
        val text = UserMemoryStore.document.value
        assertFalse(text.contains("Expired")); assertTrue(text.contains("Recent"))
        assertTrue(text.contains("Old Lumo")); assertTrue(text.contains("Manual"))
    }

    @Test fun memoryOffPausesLearningWithoutChangingSharingOrSavedNotes() = runBlocking {
        UserMemoryStore.save(app, "Keep my manually written preference.")
        UserMemoryStore.setRetentionEnabled(app, ChatProvider.LOCAL, false)
        assertTrue(UserMemoryStore.learningPreference(app, ChatProvider.LOCAL))
        assertFalse(UserMemoryStore.learnsFrom(app, ChatProvider.LOCAL))
        assertTrue(UserMemoryStore.sharesWith(app, ChatProvider.LOCAL))
        assertTrue(UserMemoryStore.prompt(app, "preference", 2000, ChatProvider.LOCAL).contains("manually written"))
        assertEquals(0, UserMemoryStore.learn(app, chat(provider = "local")) { _, _ -> error("Learning is off") })
        UserMemoryStore.setRetentionEnabled(app, ChatProvider.LOCAL, true)
        assertTrue(UserMemoryStore.learnsFrom(app, ChatProvider.LOCAL))
    }

    @Test fun offThenOnCannotCommitAnOlderInFlightMemoryResult() = runBlocking {
        val source = chat(provider = "local")
        val message = source.messages.single()
        val saved = UserMemoryStore.learn(app, source) { _, _ ->
            UserMemoryStore.setRetentionEnabled(app, ChatProvider.LOCAL, false)
            UserMemoryStore.setRetentionEnabled(app, ChatProvider.LOCAL, true)
            """{"memories":[{"id":"${message.id}","quote":"${message.text}"}]}"""
        }
        assertEquals(0, saved)
        assertTrue(UserMemoryStore.document.value.isEmpty())
    }

    @Test fun pausingRetentionDoesNotEnableAProviderWhoseLearningWasExplicitlyOff() {
        UserMemoryStore.setLearning(app, ChatProvider.LUMO, false)
        UserMemoryStore.setRetentionEnabled(app, ChatProvider.LUMO, false)
        UserMemoryStore.setRetentionEnabled(app, ChatProvider.LUMO, true)
        assertFalse(UserMemoryStore.learnsFrom(app, ChatProvider.LUMO))
        assertTrue(UserMemoryStore.sharesWith(app, ChatProvider.LUMO))
    }
}
