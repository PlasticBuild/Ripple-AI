package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader
import java.io.StringWriter
import java.util.UUID

class ChatQueueTest {
    private fun part(text: String) = QueuedChatMessage(text = text)
    private fun read(json: String) = ChatQueue.read(JsonReader(StringReader(json)))
    @Test fun joinsInOrderAndCountsSeparatorsAtTheExactCharacterBoundary() {
        assertEquals("first\n\nsecond", ChatQueue.joined(listOf(part("first"), part("second"))))
        assertNotNull(ChatQueue.joined(listOf(part("a".repeat(7999)), part("b".repeat(7999)))))
        assertNull(ChatQueue.joined(listOf(part("a".repeat(8000)), part("b".repeat(7999)))))
    }
    @Test fun acceptsEightNonemptyCanonicalIdsAndRejectsNinthBlankDuplicateOrMalformedId() {
        val eight = List(8) { part("message $it") }
        assertNotNull(ChatQueue.joined(eight)); assertNull(ChatQueue.joined(eight + part("ninth")))
        assertNull(ChatQueue.joined(emptyList())); assertNull(ChatQueue.joined(listOf(part("  "))))
        assertNull(ChatQueue.joined(listOf(eight[0], eight[0].copy(text = "duplicate"))))
        assertNull(ChatQueue.joined(listOf(QueuedChatMessage("not-a-uuid", "text"))))
        assertNull(ChatQueue.joined(listOf(QueuedChatMessage("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", "text"))))
    }
    @Test fun draftSharesTheCharacterBudgetWithoutBeingSilentlyTruncated() {
        val queued = listOf(part("a".repeat(15997)))
        assertTrue(ChatQueue.withinCharacters(queued, "b"))
        assertFalse(ChatQueue.withinCharacters(queued, "bb"))
        assertTrue(ChatQueue.withinCharacters(listOf(part("a".repeat(16000))), "  "))
    }
    @Test fun characterBudgetCountsOnlyInterMessageSeparatorsAndNonblankDrafts() {
        for (count in 0..ChatQueue.MAX_MESSAGES) {
            val parts=List(count) { part("test") }
            for (draft in listOf(""," ","hello","z".repeat(15_980),"q".repeat(16_001))) {
                val expected=(parts.map { it.text } + listOfNotNull(draft.takeUnless(String::isBlank)))
                    .joinToString("\n\n").length<=ChatQueue.MAX_CHARACTERS
                assertEquals(expected, ChatQueue.withinCharacters(parts,draft))
            }
        }
    }

    @Test fun optionalHistoryCodecRoundTripsBoundedParts() {
        val parts = listOf(part("first\nline"), part("second"))
        val output = StringWriter(); JsonWriter(output).use { ChatQueue.write(it, parts) }
        assertEquals(parts, read(output.toString()))
    }
    @Test fun malformedHistoryMetadataCannotAddOrReplaceMessageText() {
        val id = UUID.randomUUID().toString()
        for (json in listOf("{}", "[]", """[{"id":"$id","text":"one","text":"two"}]""",
            """[{"id":"$id","text":"one","unknown":"value"}]""", """[{"id":"$id","text":42}]""",
            """[{"id":"$id","text":""}]""", """[{"id":"wrong","text":"text"}]""")) assertTrue(json, read(json).isEmpty())
    }
    @Test fun visibleRowsStaySeparateWhileTheProviderAndHistoryKeepOneUserTurn() {
        val parts = listOf(part("one"), part("two"))
        val message = LumoMessage("user", ChatQueue.joined(parts)!!, id = parts.last().id, queuedParts = parts)
        val history = listOf(message, LumoMessage("assistant", "one response"))
        assertTrue(ChatQueue.valid(message)); assertEquals(2, history.size)
        val rows = ChatQueue.rows(history)
        assertEquals(listOf("one", "two", "one response"), rows.map { it.message.text })
        assertEquals(message.id, rows[0].ownerId); assertEquals(message.id, rows[1].ownerId)
        assertEquals(3, rows.map { it.message.id }.distinct().size)
        assertEquals(message.id, rows[1].message.id)
        assertFalse(ChatQueue.valid(message.copy(id = parts.first().id)))
    }
    @Test fun optionalPartsAreIgnoredWhenTheyDoNotMatchTheOriginalUserTurn() {
        val parts = listOf(part("one"))
        val message = LumoMessage("user", "different", id = parts[0].id, queuedParts = parts)
        assertFalse(ChatQueue.valid(message)); assertEquals(listOf("different"), ChatQueue.rows(listOf(message)).map { it.message.text })
        assertFalse(ChatQueue.valid(message.copy(role = "assistant", text = "one", displayText = "one")))
        assertFalse(ChatQueue.valid(message.copy(text = "one", displayText = "one", selectedTextReference = true)))
    }
}
