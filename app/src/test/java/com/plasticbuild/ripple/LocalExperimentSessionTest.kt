package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LocalExperimentSessionTest {
    @Test fun preparationCanOverlapClassificationButAnswerWaitsForExactCpuDeath() = runBlocking {
        val events = ArrayList<String>()
        val preparing = CompletableDeferred<Unit>()
        var cpuDead = false
        val cpu = object : LocalExperimentTasker {
            override suspend fun classify(): AutomaticTaskDecision {
                events += "classifying"; preparing.await()
                return AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.NONE)
            }
            override fun cancel() { events += "cancel-cpu" }
            override suspend fun closeAndProveDead() { events += "cpu-dead"; cpuDead = true }
        }
        val answer = object : LocalExperimentAnswer {
            override suspend fun prepare() { events += "preparing"; preparing.complete(Unit) }
            override suspend fun answer(): String { assertTrue(cpuDead); events += "answer"; return "Complete answer." }
            override fun cancel() { events += "cancel-npu" }
            override suspend fun closeAndProveDead() { events += "npu-dead" }
        }
        var retired = false
        assertEquals("Complete answer.", LocalExperimentSession.run(cpu, answer, {}, { assertTrue(cpuDead) }, { retired = true }))
        assertTrue(events.indexOf("preparing") < events.indexOf("cpu-dead"))
        assertTrue(events.indexOf("cpu-dead") < events.indexOf("answer"))
        assertTrue(events.indexOf("cancel-cpu") < events.indexOf("cancel-npu"))
        assertTrue(events.indexOf("cancel-npu") < events.lastIndexOf("cpu-dead"))
        assertTrue(events.lastIndexOf("cpu-dead") < events.indexOf("npu-dead"))
        assertTrue(retired)
    }

    @Test fun failedPrepareCancelsBothAndJoinsBothWithoutAnAnswerOrFallback() = runBlocking {
        val signals = ArrayList<String>()
        var answered = false
        var retired = false
        val cpu = object : LocalExperimentTasker {
            override suspend fun classify(): AutomaticTaskDecision = awaitCancellation()
            override fun cancel() { signals += "cancel-cpu" }
            override suspend fun closeAndProveDead() { assertTrue("cancel-npu" in signals); signals += "cpu-dead" }
        }
        val npu = object : LocalExperimentAnswer {
            override suspend fun prepare() { throw IOException("Synthetic prepare failure") }
            override suspend fun answer(): String { answered = true; return "forbidden" }
            override fun cancel() { signals += "cancel-npu" }
            override suspend fun closeAndProveDead() { assertTrue("cancel-cpu" in signals); signals += "npu-dead" }
        }
        assertTrue(runCatching { LocalExperimentSession.run(cpu, npu, {}, {}, { retired = true }) }.isFailure)
        assertFalse(answered); assertTrue(retired)
        assertEquals(listOf("cancel-cpu", "cancel-npu", "cpu-dead", "npu-dead"), signals)
    }

    @Test fun toolHintCannotDispatchAnswerAndUnconfirmedDeathCannotReleaseAdmission() = runBlocking {
        var answers = 0; var retired = false; var npuClosed = false
        val cpu = object : LocalExperimentTasker {
            override suspend fun classify() = AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.DOCUMENTS)
            override fun cancel() = Unit
            override suspend fun closeAndProveDead() { throw IOException("Synthetic missing death") }
        }
        val npu = object : LocalExperimentAnswer {
            override suspend fun prepare() = Unit
            override suspend fun answer(): String { answers++; return "forbidden" }
            override fun cancel() = Unit
            override suspend fun closeAndProveDead() { npuClosed = true }
        }
        assertTrue(runCatching { LocalExperimentSession.run(cpu, npu, {}, {}, { retired = true }) }.isFailure)
        assertEquals(0, answers); assertTrue(npuClosed); assertFalse(retired)
    }

    @Test fun revocationAfterCpuDeathStillPreventsAnswerAndRetiresBoth() = runBlocking {
        var current = true; var answers = 0; var npuClosed = false
        val cpu = object : LocalExperimentTasker {
            override suspend fun classify() = AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.NONE)
            override fun cancel() = Unit
            override suspend fun closeAndProveDead() { current = false }
        }
        val npu = object : LocalExperimentAnswer {
            override suspend fun prepare() = Unit
            override suspend fun answer(): String { answers++; return "forbidden" }
            override fun cancel() = Unit
            override suspend fun closeAndProveDead() { npuClosed = true }
        }
        assertTrue(runCatching { LocalExperimentSession.run(cpu, npu, { check(current) }, {}, {}) }.isFailure)
        assertEquals(0, answers); assertTrue(npuClosed)
    }
}
