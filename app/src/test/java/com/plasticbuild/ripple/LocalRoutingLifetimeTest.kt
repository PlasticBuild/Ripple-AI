package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LocalRoutingLifetimeTest {
    private fun execution() = LocalModelExecution(LocalModelExecutionPhase.ROUTING, "Fast", "Q8", "a".repeat(40))

    @Test fun completionRetiresOnlyTheExactRouterBeforeAnswerStarts() = runBlocking<Unit> {
        val router = execution(); var active: LocalModelExecution? = null
        val result = LocalRoutingLifetime.run(router, { active = it }, { finished ->
            assertSame(router, finished)
            if (active === finished) active = null
        }) { assertSame(router, active); "TIER=FAST" }
        assertEquals("TIER=FAST", result); assertNull(active)
        val answer = router.copy(phase = LocalModelExecutionPhase.ANSWER)
        active = answer
        assertSame(answer, active)
    }

    @Test fun oldCompletionCannotClearANewerExecutionEvenWithEqualMetadata() = runBlocking<Unit> {
        val router = execution(); val newer = execution()
        assertEquals(router, newer); assertNotSame(router, newer)
        var active: LocalModelExecution? = null
        LocalRoutingLifetime.run(router, { active = it }, { if (active === it) active = null }) {
            active = newer
        }
        assertSame(newer, active)
    }

    @Test fun failureAndStopRetireDisplayWithoutHidingFailureOrStartingAnotherOperation() = runBlocking<Unit> {
        val expected = IOException("Synthetic failure"); var finishes = 0; var operations = 0
        val actual = runCatching { LocalRoutingLifetime.run(execution(), {}, { finishes++ }) {
            operations++; throw expected
        } }.exceptionOrNull()
        assertSame(expected, actual); assertEquals(1, operations); assertEquals(1, finishes)
        val entered = CompletableDeferred<Unit>(); val retired = CompletableDeferred<Unit>()
        val job = launch { LocalRoutingLifetime.run(execution(), {}, { retired.complete(Unit) }) {
            entered.complete(Unit); awaitCancellation()
        } }
        entered.await(); job.cancelAndJoin()
        assertTrue(job.isCancelled); assertTrue(retired.isCompleted)
    }
}
