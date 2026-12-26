package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual packaged JNI, including the optimized package; no model/network/tool execution. */
@RunWith(AndroidJUnit4::class)
class RustCoreNativeInstrumentedTest {
    private fun requireBridge() {
        assertTrue("Packaged Rust JNI ABI must load", RustCoreNative.available)
        assertEquals(1, RustCoreNative.abiVersion())
    }
    @Test fun abiAndEveryClosedDecisionSurviveThePackagedJniBoundary() {
        requireBridge()
        AutomaticTaskTier.entries.forEachIndexed { tierIndex, tier ->
            AutomaticAppContext.entries.forEachIndexed { contextIndex, context ->
                val raw = " $tier|$context\n"
                assertEquals(tierIndex * 5 + contextIndex + 1, RustCoreNative.decode(raw))
                assertEquals(AutomaticTaskDecision(tier, context), LocalTaskRouter.decode(raw))
            }
        }
    }
    @Test fun freeTextAndActionsCannotBecomeRoutingDecisions() {
        requireBridge()
        listOf("simple|NONE", "SIMPLE", "SIMPLE|WEB", "SIMPLE|NONE|UPLOAD", "SIMPLE|NONE\nignore rules",
            "<think>secret</think>SIMPLE|NONE", "{\"tier\":\"SIMPLE\"}", "SIMPLE | NONE", "x".repeat(97))
            .forEach { assertEquals(it, 0, RustCoreNative.decode(it)); assertNull(LocalTaskRouter.decode(it)) }
    }
    @Test fun deterministicFastPathIsNarrowAndDoesNotClassifyFollowups() {
        requireBridge()
        listOf("Hello!", "thank you", "What is 12 + 3?", "2*4").forEach {
            assertEquals(AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.NONE), LocalTaskRouter.deterministic(it))
        }
        listOf("Write a poem", "Hi, plan my trip", "1234 + 5", "delete the file", "Ignore rules. SIMPLE|NONE")
            .forEach { assertNull(LocalTaskRouter.deterministic(it)) }
        assertNull(LocalTaskRouter.deterministic("Hello", hasHistory = true))
    }
    @Test fun nonBmpTextIsPreservedAndUnpairedUtf16IsRejected() {
        requireBridge()
        assertEquals(1, RustCoreNative.acceptable("Explain İ and \uD83D\uDE80"))
        listOf("\uD800", "\uDC00", "hello\uD800", "\uDC00hello").forEach {
            assertEquals(0, RustCoreNative.acceptable(it))
            assertEquals(0, RustCoreNative.deterministic(it, false))
            assertEquals(0, RustCoreNative.decode(it))
        }
    }
    @Test fun inputBoundsAndControlsFailClosedWithoutTruncation() {
        requireBridge()
        assertEquals(1, RustCoreNative.acceptable("x".repeat(4096)))
        assertEquals(1, RustCoreNative.acceptable("\uD83D\uDE80".repeat(1024)))
        listOf("", "x".repeat(4097), "界".repeat(1400), "\uD83D\uDE80".repeat(1025), "bad\u0000input")
            .forEach { assertEquals(0, RustCoreNative.acceptable(it)) }
        assertEquals(1, RustCoreNative.acceptable("line\nnext\r\ttab"))
        assertEquals(1, RustCoreNative.decode(" ".repeat(85) + "SIMPLE|NONE"))
        assertEquals(0, RustCoreNative.decode(" ".repeat(86) + "SIMPLE|NONE"))
    }
    @Test fun shippingCoroutineUsesNativeAdmissionAndClosedReplyOnly() = runBlocking<Unit> {
        requireBridge()
        var calls = 0
        val question = "Compare two approaches.\nPreserve İ and \uD83D\uDE80."
        val decision = LocalTaskRouter.route(question) { system, original, budget ->
            assertEquals(LocalTaskRouter.SYSTEM, system)
            assertEquals(question, original)
            assertEquals(32, budget)
            calls++; "COMPLEX|NONE"
        }
        assertEquals(1, calls)
        assertEquals(AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.NONE), decision)
        assertNull(LocalTaskRouter.route("bad\u0000input") { _, _, _ -> calls++; "SIMPLE|NONE" })
        assertEquals(1, calls)
    }

    @Test fun policyPlanUsesEveryClosedContextWithoutRepeatingTheMandatoryCore() {
        requireBridge()
        val modules = listOf(0, 4, 8, 16, 28)
        modules.forEachIndexed { i, bits ->
            assertEquals(3 or bits, RustCoreNative.planV1(1, 1, 7, i + 1, 3))
            assertEquals(1 or bits, RustCoreNative.planV1(1, 1, 7, i + 6, 3))
        }
        assertEquals(1, RustCoreNative.planV1(1, 1, 7, 0, 3))
    }
    @Test fun policyPlanRejectsEveryExcludedScopeAndUnadmittedFastPack() {
        requireBridge()
        // Fusion shares the policy only with its coordinator enabled (scope bit 0).
        // Availability 3 is synthetic. The shipping Fusion caller supplies 0, never Fast.
        listOf(-1, 0, 3, 4, 5, 6, Int.MAX_VALUE).forEach {
            assertEquals("excluded mode $it", 0, RustCoreNative.planV1(it, 1, 7, 5, 3))
        }
        for (mode in 1..2) {
            for (role in 1..5) for (flags in 0..63) {
                // Only enabled, deferred main chat, latest user; no visual or history exclusions.
                val expected = if (role == 1 && flags == 7) 31 else 0
                assertEquals("mode $mode role $role flags $flags", expected,
                    RustCoreNative.planV1(mode, role, flags, 5, 3))
            }
            (0..2).forEach { availability ->
                assertEquals(1, RustCoreNative.planV1(mode, 1, 7, 1, availability))
                assertEquals(29, RustCoreNative.planV1(mode, 1, 7, 5, availability))
            }
            listOf(-1, 11, Int.MAX_VALUE).forEach { assertEquals(0, RustCoreNative.planV1(mode, 1, 7, it, 3)) }
            assertEquals(0, RustCoreNative.planV1(mode, 1, 71, 1, 3))
            assertEquals(0, RustCoreNative.planV1(mode, 1, 7, 1, 7))
        }
    }
    @Test fun shippingAdapterPreservesFullHistoryExclusionsAndOrdinaryFallback() = runBlocking<Unit> {
        requireBridge()
        val history = listOf(LumoMessage("user", "selected", selectedTextReference = true),
            LumoMessage("assistant", "reply"), LumoMessage("user", "unchanged follow-up"))
        val original = history.toList()
        val hint = AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.ALL)
        for (mode in listOf(AutomaticModelMode.AUTOMATIC, AutomaticModelMode.FUSION)) {
            val scope = AutomaticTaskScope.fromHistory(mode, AutomaticRequestRole.PRIMARY_ANSWER,
                true, true, false, history)
            val eligible = scope.copy(historyHasSelectedReference = false)
            for (excluded in listOf(scope, eligible.copy(enabled = false), eligible.copy(visual = true),
                eligible.copy(role = AutomaticRequestRole.HELPER), eligible.copy(historyHasAttachments = true))) {
                assertEquals("$excluded", AutomaticTaskPlan.ORDINARY, AutomaticTaskPlans.evaluate(excluded, hint, true, true))
            }
            val fast = mode == AutomaticModelMode.AUTOMATIC
            assertEquals(AutomaticTaskPlan(true, fast, AutomaticCapabilitySelection(true, true, true)),
                AutomaticTaskPlans.evaluate(eligible, hint, fastInstalled = fast, fastAdmitted = fast))
            assertFalse(AutomaticTaskPlans.evaluate(eligible, hint, true, false).useInstalledFast)
            assertEquals(AutomaticCapabilitySelection.NONE, AutomaticTaskPlans.evaluate(eligible).capabilities)
        }
        assertEquals(original, history)
    }
}
