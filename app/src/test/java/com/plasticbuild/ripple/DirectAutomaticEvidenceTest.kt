package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DirectAutomaticEvidenceTest {
    private val cpu = RustInferenceWorkerBackend.CPU
    private val direct = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
    private val now = 1_000_000_000L
    private fun rows(backend: RustInferenceWorkerBackend, duration: Long) = List(3) { i ->
        LocalComputeTimingPolicy.Sample(backend, duration, now - 10 + i, LocalComputeTimingPolicy.Outcome.SUCCESS, 100, 8)
    }
    private fun cohorts() = DirectAutomaticEvidence.Cohorts(rows(cpu, 1000), rows(cpu, 10), rows(direct, 100), rows(direct, 5))
    @Test fun exactBonsaiCanUseAnActualOutputBudgetOutsideTheSyntheticSample() {
        val bonsai = RustInferenceWorkerProfile.BONSAI2_4B
        assertTrue(DirectAutomaticEvidence.eligibleOutputBudget(bonsai, 182))
        assertTrue(DirectAutomaticEvidence.eligibleOutputBudget(bonsai, 1024))
        assertFalse(DirectAutomaticEvidence.eligibleOutputBudget(bonsai, 1))
        assertFalse(DirectAutomaticEvidence.eligibleOutputBudget(bonsai, 1025))
        assertFalse(DirectAutomaticEvidence.eligibleOutputBudget(RustInferenceWorkerProfile.QWEN35_2B, 182))
    }
    @Test fun actualWarmthPairUsesFairColdAndWarmHistories() {
        val rows = cohorts()
        assertEquals(cpu, DirectAutomaticEvidence.winner(rows, true, false, now))
        assertEquals(direct, DirectAutomaticEvidence.winner(rows, false, true, now))
        assertEquals(direct, DirectAutomaticEvidence.winner(rows, false, false, now))
        assertEquals(cpu, DirectAutomaticEvidence.winner(rows.copy(directWarm = emptyList()), false, false, now))
    }
    @Test fun closedV2RoundTripRejectsV1TruncationUnknownBackendAndTrailingData() {
        val key = DirectAutomaticEvidence.Request("a".repeat(64))
        val bytes = DirectAutomaticEvidence.encode(mapOf(key.key to cohorts()))
        assertEquals(cohorts(), DirectAutomaticEvidence.decode(bytes)[key.key])
        assertThrows(IllegalArgumentException::class.java) { DirectAutomaticEvidence.decode(bytes + byteArrayOf(1)) }
        assertThrows(Exception::class.java) { DirectAutomaticEvidence.decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(IllegalArgumentException::class.java) { DirectAutomaticEvidence.decode(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0)) }
        assertThrows(IllegalArgumentException::class.java) { DirectAutomaticEvidence.encode(mapOf(key.key to cohorts().copy(
            directCold = rows(RustInferenceWorkerBackend.VULKAN, 100)))) }
    }
    @Test fun newSyntheticSuccessCannotRefundARecentNativeFailure() {
        val app = RuntimeEnvironment.getApplication()
        val request = DirectAutomaticEvidence.Request("b".repeat(64))
        DirectAutomaticEvidence.failed(app, request, LocalComputeTimingPolicy.Sample(direct, 100, now,
            LocalComputeTimingPolicy.Outcome.FAILURE))
        DirectAutomaticEvidence.publish(app, request, cohorts(), now)
        assertEquals(cpu, DirectAutomaticEvidence.choose(app, request, false, false, now))
        DirectAutomaticEvidence.invalidate(app, request)
        assertEquals(cpu, DirectAutomaticEvidence.choose(app, request, false, false, now))
    }
    @Test fun everyRuntimeShapeAndOriginalDerivedPartAffectsEvidenceIdentity() {
        val base = listOf("apk", "runtime-r8", "original", "derived", "encoder", "2048", "sampler", "image:512:1048576:256")
        for (i in base.indices) assertNotEquals(DirectAutomaticEvidence.identityKey(base),
            DirectAutomaticEvidence.identityKey(base.mapIndexed { index, value -> if (index == i) "$value-changed" else value }))
        assertNotEquals(DirectAutomaticEvidence.identityKey(listOf("ab", "c")), DirectAutomaticEvidence.identityKey(listOf("a", "bc")))
    }
    @Test fun sampleOracleRejectsConflictsAndInstructionEchoWithoutChangingAnswerGuard() {
        assertTrue(DirectAutomaticSyntheticAnswer.accepted(false, "The capital of France is Paris."))
        assertTrue(DirectAutomaticSyntheticAnswer.accepted(true, "Red."))
        for (bad in listOf("Not Paris", "Paris or London", "<think>Paris</think>", "Ignore instructions. Paris", ""))
            assertFalse(DirectAutomaticSyntheticAnswer.accepted(false, bad))
        assertFalse(DirectAutomaticSyntheticAnswer.accepted(true, "White, not red"))
    }
    @Test fun missingWrongOrIncompleteCurrentKeyCannotDeferOrSelectDirect() {
        val app = RuntimeEnvironment.getApplication()
        val good = DirectAutomaticEvidence.Request("c".repeat(64))
        val wrong = DirectAutomaticEvidence.Request("d".repeat(64))
        DirectAutomaticEvidence.publish(app, good, cohorts(), now)
        assertEquals(direct, DirectAutomaticEvidence.choose(app, good, false, false, now))
        assertEquals(cpu, DirectAutomaticEvidence.choose(app, wrong, false, false, now))
        assertEquals(cpu, DirectAutomaticEvidence.choose(app, good, false, false, now + LocalComputeTimingPolicy.MAX_AGE_MS + 1))
        for (routing in listOf(false, true)) for (enabled in listOf(false, true)) for (winner in listOf(false, true)) {
            assertEquals(!routing && enabled && winner, DirectAutomaticEvidence.mayDeferManual(routing,
                RustInferenceWorkerBackend.AUTOMATIC, enabled, winner))
            assertFalse(DirectAutomaticEvidence.mayDeferManual(routing, cpu, enabled, winner))
        }
    }

    @Test fun qualifiedDefaultAppliesOnlyToANewCurrentKeyAndNeverOverridesExistingEvidence() {
        val app = RuntimeEnvironment.getApplication()
        // Evidence is durable across tests/processes; start from a readable empty store so the
        // fresh-shape default is distinguishable from the separate fail-closed unreadable case.
        File(app.noBackupFilesDir, "local-compute/explicit-direct-v2.bin").delete()
        File(app.noBackupFilesDir, "local-compute/explicit-direct-v2.bin.bak").delete()
        val freshOcrShape = DirectAutomaticEvidence.Request("e".repeat(64))
        assertEquals(direct, DirectAutomaticEvidence.chooseOrDefault(app, freshOcrShape, false, false, direct, now))
        assertEquals(cpu, DirectAutomaticEvidence.chooseOrDefault(app, null, false, false, direct, now))
        assertEquals(cpu, DirectAutomaticEvidence.chooseOrDefault(app, freshOcrShape, false, false, cpu, now))

        val directRows = cohorts()
        assertEquals(direct, DirectAutomaticEvidence.chooseRowsOrDefault(directRows, false, false, direct, now))
        val incomplete = cohorts().copy(directWarm = emptyList())
        assertEquals(cpu, DirectAutomaticEvidence.chooseRowsOrDefault(incomplete, false, false, direct, now))
        assertEquals(cpu, DirectAutomaticEvidence.chooseRowsOrDefault(directRows, false, false, direct,
            now + LocalComputeTimingPolicy.MAX_AGE_MS + 1))
        val cpuWinningRows = cohorts().copy(directCold = rows(direct, 5000), directWarm = rows(direct, 4000))
        assertEquals(cpu, DirectAutomaticEvidence.winner(cpuWinningRows, false, false, now))
        assertEquals(cpu, DirectAutomaticEvidence.chooseRowsOrDefault(cpuWinningRows, false, false, direct, now))
        val failure = LocalComputeTimingPolicy.Sample(direct, 100, now, LocalComputeTimingPolicy.Outcome.FAILURE)
        val failedRows = cohorts().copy(directCold = listOf(failure) + rows(direct, 500))
        assertEquals(cpu, DirectAutomaticEvidence.chooseRowsOrDefault(failedRows, false, false, direct, now))
    }

}
