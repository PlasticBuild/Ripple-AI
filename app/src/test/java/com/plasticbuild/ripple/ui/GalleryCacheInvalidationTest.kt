package com.plasticbuild.ripple.ui

import org.junit.Assert.*
import org.junit.Test

class GalleryCacheInvalidationTest {
    private fun GalleryCacheInvalidation.observe(active: Boolean = true, visible: Boolean = true,
        resumed: Boolean = true, analysis: String = "complete-a", id: String? = "a", dependencies: String = "private:fast:v1") =
        observe(active, visible, resumed, analysis, id, dependencies)

    @Test fun anAbortedSwipePreservesTheCompletedStatusRead() {
        val cache = GalleryCacheInvalidation()
        val first = cache.observe()
        assertTrue(cache.needsFullRead(first))
        cache.complete(first)
        cache.observe(active = false)
        val returned = cache.observe()
        assertEquals(first, returned)
        assertFalse(cache.needsFullRead(returned))
    }

    @Test fun truePageExitAndActivityPauseEachInvalidateOnReturn() {
        for (paused in listOf(false, true)) {
            val cache = GalleryCacheInvalidation()
            cache.complete(cache.observe())
            cache.observe(active = false, visible = paused, resumed = !paused)
            val returned = cache.observe()
            assertTrue("Hidden or paused state must recheck sidecars", cache.needsFullRead(returned))
            cache.complete(returned)
            assertFalse(cache.needsFullRead(returned))
        }
    }

    @Test fun multipleAnalysisUpdatesDuringAnInactiveDragRequireAFullRead() {
        val cache = GalleryCacheInvalidation()
        cache.complete(cache.observe())
        cache.observe(active = false)
        cache.observe(active = false, analysis = "complete-b", id = "b")
        cache.observe(active = false, analysis = "complete-c", id = "c")
        val returned = cache.observe(analysis = "complete-c", id = "c")
        assertTrue(cache.needsFullRead(returned))
    }

    @Test fun samePhotoStageUpdatesCanReadIncrementallyButNextPhotoCannotLeaveOldPartialState() {
        val cache = GalleryCacheInvalidation()
        cache.complete(cache.observe(analysis = "ocr-a"))
        val translated = cache.observe(analysis = "translated-a")
        assertFalse(cache.needsFullRead(translated))
        val next = cache.observe(analysis = "ocr-b", id = "b")
        assertTrue(cache.needsFullRead(next))
    }

    @Test fun modelStorageAndLanguagePackChangesInvalidateWithoutLeavingThePage() {
        for (dependency in listOf("private:quality:v1", "saf-folder:fast:v1", "private:fast:translation-pack-v2")) {
            val cache = GalleryCacheInvalidation()
            cache.complete(cache.observe())
            assertTrue(cache.needsFullRead(cache.observe(dependencies = dependency)))
        }
    }

    @Test fun canceledOldReadCannotMarkNewInvalidationAsComplete() {
        val cache = GalleryCacheInvalidation()
        val old = cache.observe()
        val next = cache.observe(dependencies = "other-folder")
        cache.complete(old)
        assertTrue(cache.needsFullRead(next))
        cache.complete(next)
        assertFalse(cache.needsFullRead(next))
    }
}
