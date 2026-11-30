package com.plasticbuild.ripple
import org.junit.Assert.*
import org.junit.Test
class AssistantScreenRequestTest {
 @Test fun screenContextRequiresExplicitCurrentScreenReference() {
  listOf("What is on my screen?", "Explain this screen", "What am I looking at?").forEach { assertTrue(AssistantScreenRequest.requested(it)) }
  listOf("What is the weather?", "Explain this", "Show me a screenshot tutorial", "Look up screen sizes").forEach { assertFalse(AssistantScreenRequest.requested(it)) }
 }
}
