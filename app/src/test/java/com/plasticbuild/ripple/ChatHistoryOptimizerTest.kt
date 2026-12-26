package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPOutputStream
import android.net.NetworkCapabilities
import android.app.job.JobScheduler
import android.app.job.JobInfo
import android.content.ComponentName

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class ChatHistoryOptimizerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Test fun compressionDoesNotDelayOrRetireTheUsersWarmModel() = runBlocking {
        val use = ChatHistoryOptimizer.ModelUse(settle = { error("Idle pass cannot wait") },
            release = { error("No model was requested") })
        use.finish()
    }

    @Test fun multipleGenerationsShareOneWaitAndReleaseOnce() = runBlocking {
        var waits = 0
        var releases = 0
        var checks = 0
        val use = ChatHistoryOptimizer.ModelUse({ waits++ }, { releases++ })
        repeat(3) { use.beforeGeneration { checks++ } }
        assertEquals(1, waits)
        assertEquals(4, checks)
        use.finish()
        use.finish()
        assertEquals(1, releases)
    }

    @Test fun wakingDuringSettlingDoesNotRetireAnUnrelatedModel() = runBlocking {
        var eligible = true
        val use = ChatHistoryOptimizer.ModelUse({ eligible = false }, { error("Did not reach the model") })
        try {
            use.beforeGeneration { if (!eligible) throw kotlinx.coroutines.CancellationException("Screen on") }
            fail("Must recheck after settling")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertFalse(eligible)
        } finally { use.finish() }
    }

    private fun history() = (0 until 12).map { index ->
        LumoMessage(if (index % 2 == 0) "user" else "assistant",
            "Turn $index: Turkish İstanbul, explicit request and unresolved decision. ".repeat(10), id = "turn-$index")
    }
    private fun cache(messages: List<LumoMessage>): JSONObject {
        val candidate = requireNotNull(ChatContextSummary.candidate(messages))
        return JSONObject().put("version", 2).put("count", candidate.count)
            .put("fingerprint", candidate.fingerprint).put("summary", "Earlier turns discussed an explicit request and unresolved decision.")
    }
    @Test fun networkMustBeValidatedUnmeteredWifi() {
        fun network(transport: Int, validated: Boolean = true, unmetered: Boolean = true): NetworkCapabilities {
            val caps = NetworkCapabilities()
            Shadows.shadowOf(caps).apply {
                addTransportType(transport)
                if (unmetered) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (validated) addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            return caps
        }
        assertTrue(ChatHistoryOptimizer.eligibleNetwork(network(NetworkCapabilities.TRANSPORT_WIFI)))
        assertFalse(ChatHistoryOptimizer.eligibleNetwork(network(NetworkCapabilities.TRANSPORT_CELLULAR)))
        assertFalse(ChatHistoryOptimizer.eligibleNetwork(network(NetworkCapabilities.TRANSPORT_ETHERNET)))
        assertFalse(ChatHistoryOptimizer.eligibleNetwork(network(NetworkCapabilities.TRANSPORT_WIFI, validated = false)))
        assertFalse(ChatHistoryOptimizer.eligibleNetwork(network(NetworkCapabilities.TRANSPORT_WIFI, unmetered = false)))
    }
    @Test fun scheduledJobWaitsForChargingWifiAndAllowsWifiVpn() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        scheduler.cancelAll()
        ChatHistoryOptimizer.setEnabled(app, true)
        val job = requireNotNull(scheduler.getPendingJob(ChatHistoryOptimizer.JOB_ID))
        val request = requireNotNull(job.requiredNetwork)
        assertTrue(job.isRequireCharging)
        assertTrue(job.isRequireDeviceIdle)
        assertTrue(job.isRequireBatteryNotLow)
        assertTrue(job.isPersisted)
        assertTrue(request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertFalse(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        ChatHistoryOptimizer.ensure(app)
        assertEquals(1, scheduler.allPendingJobs.size)
        ChatHistoryOptimizer.setEnabled(app, false)
        assertNull(scheduler.getPendingJob(ChatHistoryOptimizer.JOB_ID))
    }
    @Test fun existingJobWithoutIdleConstraintIsReplacedOnUpgrade() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        scheduler.cancelAll()
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("chat_history_optimizer", true).commit()
        scheduler.schedule(JobInfo.Builder(ChatHistoryOptimizer.JOB_ID, ComponentName(app, ChatHistoryOptimizerJob::class.java))
            .setRequiresCharging(true).setPeriodic(6 * 60 * 60_000L).build())
        assertFalse(requireNotNull(scheduler.getPendingJob(ChatHistoryOptimizer.JOB_ID)).isRequireDeviceIdle)
        ChatHistoryOptimizer.ensure(app)
        assertTrue(requireNotNull(scheduler.getPendingJob(ChatHistoryOptimizer.JOB_ID)).isRequireDeviceIdle)
        assertEquals(1, scheduler.allPendingJobs.size)
        ChatHistoryOptimizer.setEnabled(app, false)
    }
    @Test fun tinyManifestStaysUncompressedWhenGzipWouldBeLarger() {
        val folder = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            val legacy = File(folder, "chat.json").apply { writeText("{}") }
            assertEquals(0L, ChatManifest.compress(folder))
            assertEquals("{}", legacy.readText())
            assertFalse(File(folder, "chat.json.gz").exists())
        } finally { folder.listFiles()?.forEach { it.delete() }; folder.delete() }
    }
    @Test fun compressionRetainsUnicodeAllMessagesAndAllowsFutureSaves() = runBlocking {
        val now = System.currentTimeMillis()
        val chat = StoredLumoChat(UUID.randomUUID().toString(), "Turkish chat", now, now, history(), "Unsent ı İ")
        try {
            ChatHistoryStore.save(app, chat)
            val saved = ChatHistoryStore.compress(app, chat.id)
            assertTrue(saved > 0)
            val folder = File(app.noBackupFilesDir, "lumo-chats/${chat.id}")
            assertFalse(File(folder, "chat.json").exists())
            assertTrue(File(folder, "chat.json.gz").isFile)
            val presentationTitle = "Turn 0: Turkish İstanbul, explicit request and unresolved…"
            // Only the derived display title changes; every stored field remains exact.
            assertEquals(chat.copy(title = presentationTitle), ChatHistoryStore.load(app, chat.id))
            assertEquals(chat.title, ChatManifest.open(ChatManifest.selected(folder)).reader(Charsets.UTF_8)
                .use { JSONObject(it.readText()).getString("title") })
            val updated = chat.copy(updatedAt = now + 1, draft = "A later unsent draft")
            ChatHistoryStore.save(app, updated)
            assertEquals(updated.copy(title = presentationTitle), ChatHistoryStore.load(app, chat.id))
            assertFalse(File(folder, "chat.json").exists())
        } finally { ChatHistoryStore.delete(app, chat.id) }
    }
    @Test fun interruptedMigrationWithBothCopiesKeepsVerifiedCompressedCopy() {
        val folder = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            val legacy = File(folder, "chat.json").apply { writeText("original complete text İ".repeat(200)) }
            val original = legacy.readBytes()
            ChatManifest.compress(folder)
            legacy.writeBytes(original) // Process stopped after commit, before old-store cleanup.
            ChatManifest.compress(folder)
            assertFalse(legacy.exists())
            assertArrayEquals(original, ChatManifest.open(ChatManifest.selected(folder)).use { it.readBytes() })
        } finally { folder.listFiles()?.forEach { it.delete() }; folder.delete() }
    }
    @Test fun gzipExpansionCannotExceedOriginalManifestLimit() {
        val file = File(app.cacheDir, UUID.randomUUID().toString() + ".gz")
        try {
            GZIPOutputStream(file.outputStream()).use { out ->
                val chunk = ByteArray(8192) { 65 }
                repeat((ChatManifest.MAX_BYTES / chunk.size).toInt() + 1) { out.write(chunk) }
            }
            try {
                ChatManifest.open(file).use { input -> val chunk = ByteArray(8192); while (input.read(chunk) >= 0) { } }
                fail("An oversized expanded manifest must be rejected")
            } catch (expected: IOException) { assertTrue(expected.message!!.contains("too large")) }
        } finally { file.delete() }
    }
    @Test fun contextSummaryKeepsRecentTurnsAndEveryPhotoAndDocumentVerbatim() {
        val photo = LumoAttachment("Selected area", listOf(LumoImage("encoded-photo", null)))
        val document = LumoAttachment("notes.txt", emptyList(), "Original document contents")
        val source = history().toMutableList().apply {
            this[0] = this[0].copy(attachments = listOf(photo, document))
        }
        val compact = ChatContextSummary.apply(source, cache(source))
        assertTrue(compact.size < source.size)
        assertEquals(source.takeLast(8), compact.takeLast(8))
        assertSame(source[0], compact.single { it.id == source[0].id })
        assertEquals(source.flatMap { it.attachments }, compact.flatMap { it.attachments })
        assertEquals(12, source.size) // UI history is untouched.
    }
    @Test fun compressedSelectionKeepsItsPrivacyMarkerWithoutMarkingOrdinaryChats() {
        val ordinary = history()
        assertFalse(SelectedTextSearch.isReference(ChatContextSummary.apply(ordinary, cache(ordinary)).first()))
        val selected = ordinary.toMutableList().apply {
            this[0] = first().copy(selectedTextReference = true)
        }
        val compact = ChatContextSummary.apply(selected, cache(selected))
        assertTrue(compact.size < selected.size)
        assertTrue(SelectedTextSearch.isReference(compact.first()))
        val modelHistory = SelectedTextSearch.modelHistory(compact)
        assertNull(modelHistory.first().displayText)
        assertEquals(compact.first().text, modelHistory.first().text)
        assertEquals(selected.takeLast(8), compact.takeLast(8))
    }
    @Test fun changedTextOrPhotoInvalidatesCachedSummary() {
        val original = history()
        val cached = cache(original)
        val edited = original.toMutableList().apply { this[0] = this[0].copy(text = "Changed request") }
        assertSame(edited, ChatContextSummary.apply(edited, cached))
        val attached = original.toMutableList().apply { this[0] = this[0].copy(attachments = listOf(LumoAttachment("Photo", listOf(LumoImage("new", null))))) }
        assertSame(attached, ChatContextSummary.apply(attached, cached))
    }
    @Test fun longerChatsAdvanceTheCachedSummaryWithoutResummarizingItsOriginalPrefix() {
        val original = history()
        val old = cache(original)
        val longer = original + (12 until 36).map { index -> LumoMessage(
            if (index % 2 == 0) "user" else "assistant", "New turn $index about another decision. ".repeat(12), id = "turn-$index") }
        val next = requireNotNull(ChatContextSummary.candidate(longer, old))
        assertTrue(next.count > old.getInt("count"))
        assertTrue(next.count <= longer.size - 8)
        assertTrue(next.source.contains(old.getString("summary")))
        assertFalse(next.source.contains("Turn 0:"))
        assertTrue(next.source.toByteArray(Charsets.UTF_8).size <= 7000)
        assertEquals("assistant", longer[next.count - 1].role)
        assertNull(ChatContextSummary.candidate(original, old)) // Already caught up.
        val edited = longer.toMutableList().apply { this[0] = this[0].copy(text = "Revised original message. ".repeat(50)) }
        val rebuilt = requireNotNull(ChatContextSummary.candidate(edited, old))
        assertFalse(rebuilt.source.contains(old.getString("summary")))
        assertTrue(rebuilt.source.contains("Revised original message"))
    }
    @Test fun shorterOrUnfinishedHistoryCannotUseOlderSummary() {
        val original = history()
        val cached = cache(original)
        val shorter = original.take(5)
        assertSame(shorter, ChatContextSummary.apply(shorter, cached))
        cached.put("count", 3)
        assertSame(original, ChatContextSummary.apply(original, cached))
    }
    @Test fun deletedChatCannotBeResurrectedByLateSummary() = runBlocking {
        val now = System.currentTimeMillis()
        val chat = StoredLumoChat(UUID.randomUUID().toString(), "test", now, now, history())
        ChatHistoryStore.save(app, chat)
        ChatHistoryStore.delete(app, chat.id)
        ChatHistoryStore.writeContextSummary(app, chat.id, cache(chat.messages).toString())
        assertFalse(File(app.noBackupFilesDir, "lumo-chats/${chat.id}").exists())
    }
}
