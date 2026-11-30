package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.EnhancedThinkingProjection
import org.junit.Assert.*
import org.junit.Test

class EnhancedThinkingProjectionTest {
    @Test fun currentAppStagesAndToolOutcomesStayTruthful() {
        val lines = EnhancedThinkingProjection.lines(listOf("Thinking locally…", "Preparing your answer…"),
            listOf(ToolEvent("Document tools", ToolPhase.STARTED), ToolEvent("Document tools", ToolPhase.SUCCEEDED)))
        assertEquals(listOf("Thinking locally…", "Preparing your answer…", "Document tools · Started", "Document tools · Completed"), lines)
    }

    @Test fun customToolTitlesNeverExposePayloadsOrAddresses() {
        val lines = EnhancedThinkingProjection.lines(emptyList(), listOf(
            ToolEvent("https://private.invalid/path?token=secret", ToolPhase.STARTED),
            ToolEvent("<think>private reasoning</think>", ToolPhase.FAILED)))
        assertEquals(listOf("Assistant tool · Started", "Assistant tool · Failed"), lines)
    }

    @Test fun preparationAndRetiredTurnExcludeEarlierActivity() {
        val stages = listOf("Old provider stage")
        val events = listOf(ToolEvent("PDF editor", ToolPhase.SUCCEEDED))
        assertEquals(listOf("Preparing attachment"), EnhancedThinkingProjection.lines(stages, events, preparing = true))
        assertTrue(EnhancedThinkingProjection.lines(stages, events, running = false).isEmpty())
    }

    @Test fun projectionBoundsAndDeduplicatesStagesAndToolEvents() {
        val stages = (0..20).map { "Stage $it " + "x".repeat(300) }
        val events = (0..30).map { ToolEvent("Device clock", ToolPhase.STARTED) }
        val lines = EnhancedThinkingProjection.lines(stages, events)
        assertEquals(36, lines.size)
        assertTrue(lines.first().startsWith("Stage 9 "))
        assertTrue(lines.take(12).all { it.length == 180 })
        assertEquals(listOf("Same", "Next"), EnhancedThinkingProjection.lines(listOf(" Same ", "Same", "Next"), emptyList()))
    }

    @Test fun unsafeStageStringsCannotBecomeActivityRows() {
        assertEquals(listOf("Preparing your answer…"), EnhancedThinkingProjection.lines(listOf(
            "https://private.invalid", "reasoning_content: hidden", "<think>secret", "bad\nline", "Preparing your answer…"), emptyList()))
        assertEquals(listOf("Object detector · Canceled"), EnhancedThinkingProjection.lines(emptyList(),
            listOf(ToolEvent("Object detector", ToolPhase.CANCELLED))))
    }
}
