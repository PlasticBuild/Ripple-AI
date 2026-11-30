package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Color as BitmapColor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.data.Snapshot
import com.plasticbuild.ripple.data.SnapshotDiskStore
import com.plasticbuild.ripple.data.SnapshotStore
import com.plasticbuild.ripple.data.RecentlyDeletedSettings
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.ui.SnapshotGallery
import com.plasticbuild.ripple.ui.theme.RippleTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Real gallery gestures and draft controls with isolated synthetic photos and preferences.
 * No home-chat registry, models, providers, GPS, sharing app or user files are accessed. */
@RunWith(AndroidJUnit4::class)
class SnapshotGalleryInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val base get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var fixture: GalleryContext
    private lateinit var disk: SnapshotDiskStore
    private var oldEntries = emptyList<Snapshot>()
    private var oldDeleted = emptyList<Snapshot>()
    private var oldUndo = emptyList<String>()
    private var oldStatus: String? = null
    private var oldLocation = ""
    private var oldThemeContext: Context? = null
    private var prepared = false
    private var chat: LumoConversation? = null
    private val showContent = mutableStateOf(true)
    private var composed = false

    private class GalleryContext(base: Context) : ContextWrapper(base) {
        val token = "ripple-gallery-ui-${UUID.randomUUID()}"
        val root = File(base.cacheDir, token).apply { check(mkdirs()) }
        private val preferences = ConcurrentHashMap.newKeySet<String>()
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = File(root, "no-backup").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "$token-$name"; preferences.add(isolated)
            return super.getSharedPreferences(isolated, mode)
        }
        // Fixture refresh cannot install, replace or cancel the user's maintenance jobs.
        override fun getSystemService(name: String): Any? = if (name == Context.JOB_SCHEDULER_SERVICE) null else super.getSystemService(name)
        fun removeOwnedFixtures() {
            check(root.parentFile!!.canonicalPath == baseContext.cacheDir.canonicalPath && root.name == token)
            root.deleteRecursively()
            preferences.forEach { baseContext.deleteSharedPreferences(it) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(name: String) = SnapshotStore::class.java.getDeclaredField(name).apply { isAccessible = true }
        .get(null) as MutableStateFlow<T>

    @Before fun prepareSyntheticGallery() {
        assumeTrue("Exclusive simulator opt-in: -e snapshotGallery true",
            InstrumentationRegistry.getArguments().getString("snapshotGallery") == "true")
        assumeTrue(!SnapshotStore.moving.value && !SnapshotAnalysisEngine.state.value.running)
        oldEntries = SnapshotStore.entries.value; oldStatus = SnapshotStore.status.value; oldLocation = SnapshotStore.location.value
        oldDeleted = SnapshotStore.recentlyDeleted.value; oldUndo = SnapshotStore.undoableDeleted.value
        oldThemeContext = ThemeSupport::class.java.getDeclaredField("app").apply { isAccessible = true }.get(null) as? Context
        fixture = GalleryContext(base)
        fixture.getSharedPreferences("circle_custom", 0).edit().putBoolean("snapshot_analysis_enabled", false)
            .putBoolean("chat_history_optimizer", false).putInt("snapshot_retention_days", 0)
            .putInt(RecentlyDeletedSettings.KEY, RecentlyDeletedSettings.DEFAULT_DAYS).commit()
        disk = SnapshotDiskStore(File(fixture.noBackupFilesDir, "snapshots"), retentionDays = 0)
        prepared = true
    }

    @After fun removeOnlySyntheticFixtures() {
        if (!prepared) return
        try {
            if (composed) {
                compose.runOnIdle { showContent.value = false }
                compose.waitForIdle()
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { chat?.close(); chat = null }
            // Drain the shared store lock after the disposed gallery cancels its refresh.
            runBlocking { SnapshotStore.refresh(fixture).join() }
        } finally {
            flow<List<Snapshot>>("mutableEntries").value = oldEntries
            flow<List<Snapshot>>("mutableDeleted").value = oldDeleted
            flow<List<String>>("mutableUndo").value = oldUndo
            flow<String?>("mutableStatus").value = oldStatus
            flow<String>("mutableLocation").value = oldLocation
            ThemeSupport::class.java.getDeclaredField("app").apply { isAccessible = true }.set(null, oldThemeContext)
            fixture.removeOwnedFixtures()
        }
    }

    private fun photo(offset: Long, color: Int): Snapshot {
        val bitmap = Bitmap.createBitmap(60, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try { requireNotNull(disk.save(bitmap, System.currentTimeMillis() + offset)) } finally { bitmap.recycle() }
    }
    private fun publish() = runBlocking { SnapshotStore.refresh(fixture).join() }
    private fun scrollTop() { compose.onNodeWithTag("snapshot-grid").performScrollToIndex(0) }
    private fun hold(snapshot: Snapshot) {
        compose.onNodeWithTag("snapshot-grid").performScrollToNode(hasTestTag("snapshot:${snapshot.id}"))
        compose.onNodeWithTag("snapshot:${snapshot.id}").performTouchInput { longClick(durationMillis = 800) }
    }

    @Test fun longHoldThenTapStagesEverySelectedPhotoAndAllowsRemovalWithoutSending() {
        val first = photo(-120_000, BitmapColor.BLUE); val second = photo(-60_000, BitmapColor.GREEN)
        publish()
        val names = mapOf(first.id to "Synthetic photo one", second.id to "Synthetic photo two")
        val inChat = mutableStateOf(false)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { chat = LumoConversation(fixture, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> error("Gallery drafts must not send") }) }
        compose.setContent { if (showContent.value) CompositionLocalProvider(LocalContext provides fixture) { RippleTheme {
            val owner = requireNotNull(chat)
            if (!inChat.value) SnapshotGallery(Modifier.fillMaxSize(), onAttachSnapshots = { _, ids ->
                SnapshotDraftAttachments.stage(owner, ids) { id ->
                    val bitmap = SnapshotStore.loadImage(fixture, id) ?: error("Synthetic image missing")
                    try { LumoAttachments.fromBitmap(bitmap, names.getValue(id)) } finally { bitmap.recycle() }
                }
            }, onChat = { inChat.value = true })
            else PendingChatAttachments(owner.stagedAttachments, true, MaterialTheme.colorScheme.onSurface,
                Brush.linearGradient(listOf(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.surfaceVariant)),
                MaterialTheme.colorScheme.outline, owner::removeStagedAttachment)
        } } }
        composed = true
        hold(first)
        compose.onNodeWithTag("snapshot-grid").performScrollToNode(hasTestTag("snapshot:${second.id}"))
        compose.onNodeWithTag("snapshot:${second.id}").performClick()
        scrollTop()
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        compose.onNodeWithText("Attach to chat").performClick()
        compose.waitUntil(10_000) { inChat.value }
        compose.runOnIdle {
            assertEquals(2, requireNotNull(chat).stagedAttachments.size)
            assertTrue(requireNotNull(chat).messages.isEmpty()); assertEquals(0, requireNotNull(chat).submitted)
        }
        compose.onNodeWithContentDescription("Preview unsent Synthetic photo one").assertExists()
        compose.onNodeWithContentDescription("Remove unsent Synthetic photo one").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("Synthetic photo two"), requireNotNull(chat).stagedAttachments.map { it.name })
            assertTrue(requireNotNull(chat).messages.isEmpty())
        }
    }

    @Test fun clearConfirmationCanBeCancelledAndConfirmedClearKeepsPinnedPhoto() {
        val pinned = photo(-120_000, BitmapColor.BLUE); val unpinned = photo(-60_000, BitmapColor.GREEN)
        disk.setPinned(pinned.id, true); publish()
        compose.setContent { if (showContent.value) CompositionLocalProvider(LocalContext provides fixture) { RippleTheme {
            SnapshotGallery(Modifier.fillMaxSize(), onAttachSnapshots = { _, _ -> error("Not attaching") }, onChat = {})
        } } }
        composed = true
        compose.onNodeWithTag("snapshot-grid").performScrollToNode(hasText("Delete all unpinned"))
        compose.onNodeWithText("Delete all unpinned").performClick()
        compose.onNodeWithText("Pinned snapshots will be kept.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Keep").performClick()
        compose.runOnIdle { assertEquals(setOf(pinned.id, unpinned.id), SnapshotStore.entries.value.map { it.id }.toSet()) }
        compose.onNodeWithText("Delete all unpinned").performClick()
        compose.onNodeWithText("Delete unpinned").performClick()
        // Recovery is explicitly enabled in this fixture. Deletion removes the active
        // entry but intentionally retains its originals in Recently deleted.
        compose.waitUntil(10_000) {
            SnapshotStore.entries.value.map { it.id } == listOf(pinned.id) &&
                SnapshotStore.recentlyDeleted.value.map { it.id } == listOf(unpinned.id) &&
                SnapshotStore.undoableDeleted.value == listOf(unpinned.id)
        }
        compose.onNodeWithText("Undo").assertDoesNotExist()
        compose.onNodeWithText("snapshots moved to Recently deleted", substring = true).assertDoesNotExist()
        val now = System.currentTimeMillis()
        assertTrue(disk.find(pinned.id, now)!!.pinned)
        assertTrue(disk.hasFiles(pinned.id))
        assertNull(disk.find(unpinned.id, now))
        val trashed = disk.listDeleted(now).single()
        assertEquals(unpinned.id, trashed.id); assertNotNull(trashed.deletedAt)
        assertFalse(trashed.pinned); assertTrue(disk.hasFiles(unpinned.id))
    }

    @Test fun automaticCloseRetainsSelectedPixelsAfterUiOwnerClears() {
        assumeTrue("Never replace an existing frozen capture", BitmapRepository.getScreenshot() == null)
        val capture = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888).apply {
            eraseColor(BitmapColor.RED)
            for (y in 70 until 250) for (x in 40 until 160) setPixel(x, y, BitmapColor.GREEN)
        }
        var queued: kotlinx.coroutines.Job? = null
        try {
            // The real close/retention seam, with the same image-space bounds emitted by SelectionCanvas.
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                BitmapRepository.setScreenshot(capture, fixture)
                assertTrue(BitmapRepository.selectCaptureRegion(capture,
                    CaptureSaveRegion.from(Rect(40, 70, 160, 250), capture.width, capture.height)))
                queued = BitmapRepository.finishCapture(capture)
                assertNotNull(queued)
                assertNull(BitmapRepository.finishCapture(capture))
                BitmapRepository.clear()
            }
            runBlocking { requireNotNull(queued).join() }
            val saved = SnapshotStore.entries.value.single()
            assertEquals(120, saved.width); assertEquals(180, saved.height)
            val decoded = runBlocking { SnapshotStore.loadImage(fixture, saved.id) } ?: error("Synthetic crop missing")
            try {
                assertEquals(120, decoded.width); assertEquals(180, decoded.height)
                for ((x, y) in listOf(0 to 0, 60 to 90, 119 to 179)) {
                    val pixel = decoded.getPixel(x, y)
                    assertTrue(BitmapColor.green(pixel) > 220 && BitmapColor.red(pixel) < 35 && BitmapColor.blue(pixel) < 35)
                }
            } finally { decoded.recycle() }
            assertFalse(capture.isRecycled)
            assertEquals(BitmapColor.RED, capture.getPixel(0, 0))
            assertEquals(0, SnapshotStore.retentionDays(fixture))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                if (BitmapRepository.getScreenshot() === capture) BitmapRepository.clear()
            }
            runBlocking { queued?.join() }
            capture.recycle()
        }
    }
}
