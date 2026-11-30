package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LocalScenarioCoordinatorTest {
    private class Port(private val calls: Int) : ScenarioPort {
        var step = 1
        var opened = 0
        var closed = 0
        var closeResult = 1
        val accepted = ArrayList<Pair<Int, String>>()
        override fun open(question: String, source: String, agents: Int, rounds: Int, contextTokens: Int): Long {
            opened++
            assertEquals(calls, agents * rounds + 1)
            assertEquals(4096, contextTokens)
            return 17
        }
        override fun query(id: Long, field: Int): Int {
            assertEquals(17L, id)
            return when (field) { 1 -> step; 2 -> calls; 3 -> if (step == calls) 512 else 192; 4 -> if (step > calls) 1 else 0; else -> -1 }
        }
        override fun read(id: Long, kind: Int): String? = when (kind) {
            1 -> "Perspective prompt $step"; 2 -> "Hypothetical report"; 3 -> "Bounded scenario instructions"; else -> null
        }
        override fun accept(id: Long, sequence: Int, reply: String): Int {
            assertEquals(step, sequence)
            accepted += sequence to reply
            step++
            return 1
        }
        override fun close(id: Long): Int { assertEquals(17L, id); closed++; return closeResult }
    }

    @Test fun defaultAndThoroughExecuteExactlyThreeAndSevenSequentialCalls() = runBlocking<Unit> {
        for (thorough in listOf(false, true)) {
            val port = Port(if (thorough) 7 else 3)
            val progress = ArrayList<Pair<Int, Int>>()
            val outputs = ArrayList<Int>()
            val report = LocalScenarioCoordinator.run(LocalScenarioRequest("What if?", "Public source"),
                thorough, port, { true }, { step, total -> progress += step to total },
                complete = { system, prompt, output ->
                    assertEquals("Bounded scenario instructions", system)
                    assertEquals("Perspective prompt ${port.step}", prompt)
                    outputs += output
                    "Possible outcome ${port.step}"
                })
            assertEquals("Hypothetical report", report)
            assertEquals((1..port.accepted.size).toList(), port.accepted.map { it.first })
            assertEquals(if (thorough) 7 else 3, port.accepted.size)
            assertEquals(port.accepted.size, progress.size)
            assertEquals(List(outputs.size - 1) { 192 } + 512, outputs)
            assertEquals(1, port.opened); assertEquals(1, port.closed)
        }
    }

    @Test fun revokedOwnerAfterModelReturnNeverAcceptsOrPublishesThatResult() = runBlocking<Unit> {
        val port = Port(3); var current = true
        assertTrue(runCatching {
            LocalScenarioCoordinator.run(LocalScenarioRequest("What if?", ""), false, port,
                { current }, { _, _ -> }, complete = { _, _, _ -> current = false; "Late reply" })
        }.exceptionOrNull() is IOException)
        assertTrue(port.accepted.isEmpty()); assertEquals(1, port.closed)
    }

    @Test fun cancellationClosesOnlyItsNativeHandleAndStartsNoNextPass() = runBlocking<Unit> {
        val port = Port(3); val entered = CompletableDeferred<Unit>()
        val work = async {
            LocalScenarioCoordinator.run(LocalScenarioRequest("What if?", ""), false, port,
                { true }, { _, _ -> }, complete = { _, _, _ -> entered.complete(Unit); awaitCancellation() })
        }
        withTimeout(5_000) { entered.await() }
        work.cancelAndJoin()
        assertTrue(work.isCancelled); assertTrue(port.accepted.isEmpty()); assertEquals(1, port.closed)
    }

    @Test fun cleanupFailureIsSuppressedOntoOriginalModelFailure() = runBlocking<Unit> {
        val port = Port(3).apply { closeResult = -4 }
        val original = IOException("Synthetic model failure")
        val actual = runCatching {
            LocalScenarioCoordinator.run(LocalScenarioRequest("What if?", ""), false, port,
                { true }, { _, _ -> }, complete = { _, _, _ -> throw original })
        }.exceptionOrNull()
        val propagated = requireNotNull(actual)
        // Coroutine stack recovery may copy IOException at the withTimeout boundary.
        // Preserve the exact originating failure and its cleanup evidence.
        assertEquals(original.javaClass, propagated.javaClass)
        assertEquals(original.message, propagated.message)
        assertSame(original, propagated.cause ?: propagated)
        assertEquals(1, original.suppressed.size)
        assertTrue(original.suppressed.single() is IllegalStateException)
        assertEquals("Scenario cleanup failed.", original.suppressed.single().message)
        assertTrue(port.accepted.isEmpty())
        assertEquals(1, port.closed)
    }

    @Test fun ownDeadlineClosesTheSessionWithoutASecondCall() = runBlocking<Unit> {
        val port = Port(3)
        assertTrue(runCatching {
            LocalScenarioCoordinator.run(LocalScenarioRequest("What if?", ""), false, port,
                { true }, { _, _ -> }, complete = { _, _, _ -> awaitCancellation() }, timeoutMs = 20)
        }.exceptionOrNull() is TimeoutCancellationException)
        assertTrue(port.accepted.isEmpty()); assertEquals(1, port.closed)
    }

    @Test fun intentIsExplicitAndChecksUtf8RatherThanSilentlyTruncatingReferences() {
        assertFalse(LocalScenarioIntent.requested("Tell me about scenario analysis"))
        assertTrue(LocalScenarioIntent.requested("  Explore scenario: What if?"))
        assertEquals(LocalScenarioRequest("What if?", "Public reference\nSecond line"),
            LocalScenarioIntent.parse("Explore scenario: What if?\nSources:\nPublic reference\nSecond line"))
        assertTrue(runCatching { LocalScenarioIntent.parse("Explore scenario: " + "é".repeat(385)) }.isFailure)
        assertTrue(runCatching { LocalScenarioIntent.parse("Explore scenario: What if?\nSources:\n" + "é".repeat(16_385)) }.isFailure)
        assertTrue(runCatching { LocalScenarioIntent.parse("Explore scenario: ") }.isFailure)
    }
}
