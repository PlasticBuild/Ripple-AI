package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class LocalModelReadinessTest {
    @get:Rule val temporary = TemporaryFolder()
    private val initial = LocalModelReadinessKey(0L, "balanced", emptySet(), emptySet(), 0)

    @Test fun repeatedProgressRecompositionsReuseOneOffCallerThreadInspection() = runBlocking {
        val caller = Thread.currentThread()
        val inspections = AtomicInteger()
        val cache = LocalModelReadinessCache {
            assertNotSame(caller, Thread.currentThread())
            inspections.incrementAndGet()
            LocalModelReadiness(setOf("balanced", "quality"))
        }
        repeat(100) { assertTrue(cache.read(initial).usable("balanced", false)) }
        assertEquals(1, inspections.get())
    }

    @Test fun installationSelectionImportedCatalogAndResumeChangesInvalidate() = runBlocking {
        val inspected = mutableListOf<LocalModelReadinessKey>()
        val cache = LocalModelReadinessCache { key ->
            inspected += key
            LocalModelReadiness(setOf(key.selectedProfileId), key.importedIds)
        }
        val keys = listOf(initial, initial.copy(installationRevision = 1), initial.copy(selectedProfileId = "high_quality"),
            initial.copy(importedIds = setOf("import-one")), initial.copy(importedCatalogIds = setOf("import-one")),
            initial.copy(resumeRevision = 1))
        keys.forEach { key -> cache.read(key); cache.read(key) }
        assertEquals(keys, inspected)
    }

    @Test fun aDeletedPackIsRecheckedOnResumeWithoutChangingModelSelection() = runBlocking {
        val marker = File(temporary.newFolder(), "installed").apply { writeText("tiny fixture") }
        val cache = LocalModelReadinessCache {
            LocalModelReadiness(if (marker.isFile) setOf("balanced") else emptySet())
        }
        assertTrue(cache.read(initial).usable("balanced", false))
        assertTrue(marker.delete())
        assertFalse(cache.read(initial.copy(resumeRevision = 1)).usable("balanced", false))
        assertEquals("balanced", initial.selectedProfileId)
    }

    @Test fun queueCompletionAndDeletionRefreshAllProfilesIndependentlyOfSelectedPack() = runBlocking {
        var installed = setOf("balanced")
        val cache = LocalModelReadinessCache { LocalModelReadiness(installed) }
        assertEquals(setOf("balanced"), cache.read(initial).installedProfiles)
        installed = setOf("balanced", "quality", "high_quality")
        assertEquals(installed, cache.read(initial.copy(installationRevision = 2)).installedProfiles)
        installed = setOf("quality", "qwen35_2b_q4")
        val removed = cache.read(initial.copy(installationRevision = 3))
        assertFalse(removed.usable("balanced", false))
        // Build 60: two remaining chat-and-photo packs still make Fusion usable; one does not.
        assertTrue(removed.usable("balanced", true))
        installed = setOf("qwen35_2b_q4")
        assertFalse(cache.read(initial.copy(installationRevision = 4)).usable("balanced", true))
    }

    @Test fun simultaneousReadersShareAnInspection() = runBlocking {
        val inspections = AtomicInteger()
        val cache = LocalModelReadinessCache {
            inspections.incrementAndGet(); delay(20)
            LocalModelReadiness(setOf("balanced"))
        }
        val results = List(12) { async { cache.read(initial) } }.awaitAll()
        assertEquals(1, inspections.get())
        assertTrue(results.all { it.installedProfiles == setOf("balanced") })
    }

    @Test fun cancelledInspectionCannotPopulateAReusableSnapshot() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val inspections = AtomicInteger()
            val cache = LocalModelReadinessCache {
                if (inspections.incrementAndGet() == 1) {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                LocalModelReadiness(setOf("balanced"))
            }
            val pending = launch { cache.read(initial) }
            started.await(); pending.cancel(); release.complete(Unit); pending.join()
            assertEquals(setOf("balanced"), cache.read(initial).installedProfiles)
            assertEquals(2, inspections.get())
        }
    }
    @Test fun fusionNeedsAnyTwoChatAndPhotoPacksWhileSingleModelStaysIndependent() {
        val standard = setOf("quality", "bonsai2_4b_q2")
        assertEquals(standard, LocalModelCatalog.requiredFusionIds)
        // Build 60 item 18: optional chat-and-photo packs can replace any missing standard pack.
        standard.forEach { missing ->
            val partial = LocalModelReadiness(standard - missing + setOf("max_quality", "ultra_quality"))
            assertTrue("Optional packs can replace $missing", partial.usable("max_quality", true))
            assertTrue(partial.usable("max_quality", false))
        }
        assertTrue(LocalModelReadiness(setOf("max_quality", "ultra_quality")).usable("automatic", true))
        assertFalse(LocalModelReadiness(setOf("ultra_quality")).usable("ultra_quality", true))
        assertTrue(LocalModelReadiness(standard).usable("ultra_quality", true))
        assertFalse(LocalModelReadiness(standard).usable("ultra_quality", false))
    }
    @Test fun automaticReadinessUsesAnyInstalledPackWithoutRequiringFusionOrTheSavedManualPack() {
        val onlyQuality = LocalModelReadiness(setOf("quality"))
        assertTrue(onlyQuality.usable("automatic", false))
        assertFalse(onlyQuality.usable("balanced", false))
        assertFalse(onlyQuality.usable("automatic", true))
        assertFalse(LocalModelReadiness().usable("automatic", false))
    }

}
