package com.plasticbuild.ripple

import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Named-model policy and sequencing only. No model, device, network or invented residency. */
class LocalManualChatAdmissionTest {
    private val selected = LocalModelCatalog.maxQuality
    private val mib = 1024L * 1024L
    private fun resources(bytes: Long? = 3600 * mib, thermal: Int = 0) =
        LocalDeviceResources(bytes, false, true, 100, false, thermal, true)
    @Test fun preparedFourBReuseNeedsTheAuthenticatedExactSelectedIdentity() = runBlocking {
        var releases = 0; var reads = 0
        val result = LocalFusionAdmission.chooseManualChat(selected, resources(), selected.id,
            releaseIdle = { releases++; true }, readResources = { reads++; resources(6000 * mib) })
        assertEquals(selected.id, result.choice?.profileId)
        assertEquals(0, releases); assertEquals(0, reads)
        for (resident in listOf(null, LocalModelCatalog.highQuality.id, "unverified")) {
            val denied = LocalFusionAdmission.chooseManualChat(selected, resources(), resident, null) { error("No release means no reread") }
            assertNull(denied.choice); assertEquals(5600 * mib, denied.rejection?.requiredBytes)
            assertFalse(requireNotNull(denied.rejection).sameModelWarm)
        }
    }
    @Test fun measuredWarmShortfallReleasesOnceThenReadmitsOnlyTheNamedColdModel() = runBlocking {
        var releases = 0; var reads = 0
        val result = LocalFusionAdmission.chooseManualChat(selected, resources(2800 * mib), selected.id,
            releaseIdle = { releases++; true }, readResources = { reads++; assertEquals(1, releases); resources(6000 * mib) })
        assertEquals(selected.id, result.choice?.profileId)
        assertEquals(1, releases); assertEquals(1, reads)
    }
    @Test fun releaseDoesNotSubstituteASmallerModelOrRetainOldWarmCredit() = runBlocking {
        val result = LocalFusionAdmission.chooseManualChat(selected, resources(2800 * mib), selected.id,
            releaseIdle = { true }, readResources = { resources(3300 * mib) })
        assertNull(result.choice)
        val rejected = requireNotNull(result.rejection)
        assertEquals(5600 * mib, rejected.requiredBytes); assertEquals(3300 * mib, rejected.availableBytes)
        assertFalse(rejected.sameModelWarm); assertTrue(rejected.afterIdleRelease)
    }
    @Test fun prepareAndOtherNonOptedInCallersCannotReleaseAnIdleWorker() = runBlocking {
        val result = LocalFusionAdmission.chooseManualChat(selected, resources(2800 * mib), selected.id,
            releaseIdle = null, readResources = { error("No release means no reread") })
        assertNull(result.choice); assertTrue(requireNotNull(result.rejection).sameModelWarm)
        assertFalse(requireNotNull(result.rejection).afterIdleRelease)
    }
    @Test fun severeHeatAndUnknownOrInvalidRamDoNotTriggerReleaseAndHaveSeparateReasons() = runBlocking {
        for ((snapshot, reason) in listOf(resources(null) to LocalModelAdmissionRejection.Reason.UNKNOWN_MEMORY,
                resources(0) to LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY,
                resources(-1) to LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY,
                resources(6000 * mib, PowerManager.THERMAL_STATUS_SEVERE) to LocalModelAdmissionRejection.Reason.SEVERE_HEAT)) {
            val result = LocalFusionAdmission.chooseManualChat(selected, snapshot, selected.id,
                releaseIdle = { error("No measured safe memory-only release") }, readResources = { error("No reread") })
            assertNull(result.choice); assertEquals(reason, result.rejection?.reason)
        }
        val memory = LocalFusionPolicy.rejection(setOf(selected.id), resources(), LocalModelTask.CHAT)
        assertTrue(memory.message().contains("RAM")); assertFalse(memory.message().contains("cool"))
    }
    @Test fun manualVisionUtilitiesAndTextOnlyNpuProfilesKeepTheirPreviousAdmissionPath() {
        assertTrue(LocalFusionAdmission.manualChatEligible(selected, LocalModelTask.CHAT))
        assertFalse(LocalFusionAdmission.manualChatEligible(selected, null))
        LocalModelTask.entries.filter { it != LocalModelTask.CHAT }.forEach {
            assertFalse(LocalFusionAdmission.manualChatEligible(selected, it))
        }
        for (profile in listOf(LocalModelCatalog.smallestProfile, LocalModelCatalog.qwen35Text, LocalModelCatalog.liteRtGemma4Sm8750))
            assertFalse(LocalFusionAdmission.manualChatEligible(profile, LocalModelTask.CHAT))
    }
    @Test fun actualImagesDefeatChatHintWarmCreditAtTheFinalDispatchBoundary() {
        assertEquals(selected.id, LocalFusionAdmission.photoDispatch(selected, LocalModelTask.CHAT, false, resources(), true).choice?.profileId)
        for ((hint, images) in listOf(LocalModelTask.CHAT to true, LocalModelTask.VISION to false, LocalModelTask.VISION to true,
                null to false, null to true)) {
            val result = LocalFusionAdmission.photoDispatch(selected, hint, images, resources(), true)
            assertNull(result.choice); assertEquals(10240 * mib, result.rejection?.requiredBytes)
            assertFalse(requireNotNull(result.rejection).sameModelWarm)
        }
    }
    @Test fun replacedOrUnauthenticatedWorkerMustFitTheOriginalColdDispatchBudget() {
        val denied = LocalFusionAdmission.photoDispatch(selected, LocalModelTask.CHAT, false, resources(), false)
        assertNull(denied.choice); assertEquals(5600 * mib, denied.rejection?.requiredBytes)
        assertEquals(selected.id, LocalFusionAdmission.photoDispatch(selected, LocalModelTask.CHAT, false, resources(5600 * mib), false).choice?.profileId)
        assertNull(LocalFusionAdmission.photoDispatch(selected, LocalModelTask.CHAT, false,
            resources(6000 * mib, PowerManager.THERMAL_STATUS_SEVERE), true).choice)
    }
    @Test fun cancellationDuringJoinedReleaseCannotReachRereadOrAChoice() {
        var releases = 0; var reads = 0
        val failure = runCatching { runBlocking {
            LocalFusionAdmission.chooseManualChat(selected, resources(2800 * mib), selected.id,
                releaseIdle = { releases++; currentCoroutineContext().job.cancel(); true },
                readResources = { reads++; resources(6000 * mib) })
        } }.exceptionOrNull()
        assertTrue(failure is CancellationException); assertEquals(1, releases); assertEquals(0, reads)
    }
}
