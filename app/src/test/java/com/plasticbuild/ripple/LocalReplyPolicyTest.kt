package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalReplyPolicyTest {
    @Test fun shortAnswerAndThinkingBudgetRemainUnchanged() {
        assertEquals("A complete answer.", LocalReplyPolicy(50).apply("A complete answer."))
        val long = "a long answer ".repeat(100)
        assertEquals(long, LocalReplyPolicy(null, true).apply(long))
        assertEquals("", LocalReplyPolicy(null, true).instructions())
    }

    @Test fun longNaturalAnswerEndsAtAReadableBoundaryAndFitsItsBudget() {
        val answer = "This is a complete first sentence. Another sentence provides much more detail than needed."
        val bounded = LocalReplyPolicy(50).apply(answer)
        assertEquals("This is a complete first sentence.", bounded)
        assertTrue(bounded.codePointCount(0, bounded.length) <= 50)
    }

    @Test fun wordsAndUnicodeNeverProduceAnUnpairedSurrogate() {
        for (answer in listOf("A useful answer with several ordinary words ".repeat(8), "😀".repeat(60), "汉".repeat(60))) {
            val bounded = LocalReplyPolicy(50).apply(answer)
            assertTrue(bounded.codePointCount(0, bounded.length) <= 50)
            assertTrue(bounded.endsWith("…"))
            var i = 0
            while (i < bounded.length) {
                if (Character.isHighSurrogate(bounded[i])) { assertTrue(i + 1 < bounded.length && Character.isLowSurrogate(bounded[i + 1])); i++ }
                else assertFalse(Character.isLowSurrogate(bounded[i]))
                i++
            }
        }
    }

    @Test fun structuredToolAndCodeOutputsRemainCompleteForTheirExistingRouter() {
        for (answer in listOf("  {\"ripple_tool\":{\"input\":\"${"x".repeat(100)}\"}}", "[${"1,".repeat(100)}0]", "<record>${"x".repeat(100)}</record>", "```json\n{\"x\":\"${"x".repeat(100)}\"}\n```"))
            assertEquals(answer, LocalReplyPolicy(50).apply(answer))
    }

    @Test fun boundedPreviewDoesNotChangeWhenMoreTextIsGenerated() {
        val policy = LocalReplyPolicy(50)
        val prefix = "A useful natural answer with enough ordinary words to reach its display budget."
        assertEquals(policy.apply(prefix), policy.apply(prefix + " More generated details."))
        assertTrue(policy.instructions().contains("50 Unicode characters"))
    }

    @Test fun terminalPunctuationAtTheExactCharacterBudgetIsRetained() {
        val complete = "x".repeat(49) + "."
        assertEquals(complete, LocalReplyPolicy(50).apply(complete + " More detail would exceed the budget."))
        assertEquals(50, complete.codePointCount(0, complete.length))
    }

    @Test fun quotedCompleteSentencesDoNotReceiveAnArtificialEllipsis() {
        val complete = "The final instruction is \"Wash the fruit.\""
        assertEquals(complete, LocalReplyPolicy(50).apply(complete + " Additional explanation is longer than the remaining space."))
    }

    @Test fun completeUnicodeSentenceStaysWithinCodePointBudget() {
        val complete = "\uD83D\uDE00".repeat(30) + " Done."
        val bounded = LocalReplyPolicy(50).apply(complete + " Extra words cannot all fit within this answer budget.")
        assertEquals(complete, bounded)
        assertTrue(bounded.codePointCount(0, bounded.length) <= 50)
    }

    @Test fun aModelGeneratedEllipsisIsPreservedRatherThanPresentedAsComplete() {
        for (answer in listOf("The model stopped here...", "The model stopped here\u2026"))
            assertEquals(answer, LocalReplyPolicy(50).apply(answer))
    }

    @Test fun conciseInstructionRequestsACompleteAnswerWithoutChangingStructuredProtocol() {
        val instruction = LocalReplyPolicy(300).instructions()
        assertTrue(instruction.contains("300 Unicode characters"))
        assertTrue(instruction.contains("complete sentences and finish the answer"))
        assertTrue(instruction.contains("Keep required structured tool requests complete and unchanged."))
        assertEquals("", LocalReplyPolicy(null, true).instructions())
    }

    @Test fun anOverBudgetNumberedPlanCannotEndAtAnEmptyNextStep() {
        val first = "To learn fractions effectively, follow this structured three-step plan:\n" +
            "1.  **Visualize the Whole**: Break the concept of \"whole number\" into equal parts " +
            "(e.g., 5 apples divided into 2 groups) to understand what a fraction is—a part of a whole."
        val answer = first + "\n2. Practice combining equal parts using several examples.\n3. Review what you learned and solve exercises."
        val bounded = LocalReplyPolicy(300).apply(answer)
        assertEquals(first + "…", bounded)
        assertFalse(bounded.endsWith("\n2."))
        assertTrue(bounded.codePointCount(0, bounded.length) <= 300)
    }

    @Test fun aClippedListKeepsItsOmissionVisibleEvenAfterACompleteFirstItem() {
        val first = "1. Learn the meaning of numerator and denominator with equal parts."
        val answer = first + "\n2. Practice with several examples before combining fractions.\n3. Review your results."
        val bounded = LocalReplyPolicy(90).apply(answer)
        assertEquals(first + "…", bounded)
        assertTrue(bounded.codePointCount(0, bounded.length) <= 90)
    }

    @Test fun completeShortListsAndOrdinarySentencesEndingInNumbersStayIntact() {
        val complete = "1. Learn equal parts.\n2. Practice examples.\n3. Review fractions."
        assertEquals(complete, LocalReplyPolicy(300).apply(complete))
        val year = "Fighting associated with the war ended in 1815."
        assertEquals(year, LocalReplyPolicy(50).apply(year + " More historical detail follows the completed sentence."))
        val decimal = "The correct result of this calculation is 0.5."
        assertEquals(decimal, LocalReplyPolicy(50).apply(decimal + " More explanation cannot fit in the same answer."))
    }

    @Test fun listGuidanceFitsAllRequestedItemsWithoutChangingThinkingOrToolRecords() {
        val instruction = LocalReplyPolicy(300).instructions()
        assertTrue(instruction.contains("fit every requested item in the budget"))
        assertTrue(instruction.contains("shorten each item and omit introductions"))
        assertTrue(instruction.contains("Keep required structured tool requests complete and unchanged."))
        assertEquals("", LocalReplyPolicy(null, true).instructions())
        val record = "{\"ripple_tool\":{\"input\":\"${"x".repeat(500)}\"}}"
        assertEquals(record, LocalReplyPolicy(50).apply(record))
    }

    @Test fun aListMarkerBeyondTheVisibleBudgetCannotRewriteABoundedSentence() {
        val policy = LocalReplyPolicy(50)
        val complete = "One two three four five six seven eight nine tenx."
        assertEquals(50, complete.codePointCount(0, complete.length))
        val prose = complete + " More ordinary explanation exceeds the visible budget."
        assertEquals(complete, policy.apply(prose))
        assertEquals(complete, policy.apply(prose + "\n1. A later list item."))
    }

}
