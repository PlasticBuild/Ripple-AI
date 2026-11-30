package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ChatTitleCacheTest {
    private fun visible(text: String) = listOf(LumoMessage("user", text, id = "user-message"))

    @Test fun equivalentSourceReusesResultEvenWhenItIsADifferentStringInstance() {
        val cache = ChatTitleCache()
        val original = "A title   with extra whitespace"
        val result = cache.title(visible(original), "", false)
        assertEquals("A title with extra whitespace", result)
        val equal = original.toCharArray().concatToString()
        assertNotSame(original, equal)
        repeat(4) { assertSame(result, cache.title(visible(equal), "Different draft $it", false)) }
    }

    @Test fun editingOrReplacingFirstVisibleMessageInvalidatesOnlyTheDerivedTitle() {
        val cache = ChatTitleCache()
        val original = visible("First   message")
        val firstTitle = cache.title(original, "", false)
        val changed = original.map { it.copy(displayText = "Corrected\tmessage") }
        assertEquals("Corrected message", cache.title(changed, "", false))
        assertEquals("First message", cache.title(original, "", false))
        assertNotSame(firstTitle, cache.title(original, "", false)) // A single entry, not an unbounded map.
        assertEquals("Replacement question", cache.title(visible("Replacement question"), "", false))
        assertEquals("First   message", original.single().text)
    }

    @Test fun whitespaceAndEightyCharacterNormalizationRemainExact() {
        val cache = ChatTitleCache()
        assertEquals("one two three", cache.title(visible(" \t one\r\n two\u000B\u000Cthree \t"), "", false))
        assertEquals("left\u00A0right", cache.title(visible("\u00A0left\u00A0right\u00A0"), "", false))
        assertEquals("x".repeat(80), cache.title(visible("x".repeat(160)), "", false))
        assertEquals("first " + "x".repeat(74), cache.title(visible(" first\t" + "x".repeat(200)), "", false))
    }

    @Test fun hiddenPromptsAndAssistantRepliesNeverBecomeTitleSources() {
        val cache = ChatTitleCache()
        val messages = listOf(LumoMessage("user", "HIDDEN PROMPT MUST NOT APPEAR", displayText = null),
            LumoMessage("assistant", "An assistant answer"), LumoMessage("user", " \t "),
            LumoMessage("user", "Visible question", displayText = "Visible question"))
        assertEquals("Visible question", cache.title(messages, "Draft", false))
        assertEquals("Draft", cache.title(messages.take(2), "Draft", false))
        assertEquals("Screen search", cache.title(messages.take(2), "Draft", true))
    }

    @Test fun blankChangingDraftAndPhotoFallbacksRemainIndependent() {
        val cache = ChatTitleCache()
        assertEquals("New conversation", cache.title(emptyList(), "  \t", false))
        assertEquals("First draft", cache.title(emptyList(), "First   draft", false))
        assertEquals("Next draft", cache.title(emptyList(), "Next\tdraft", false))
        val photo = LumoMessage("user", "Hidden picture instructions",
            listOf(LumoAttachment("Photo", listOf(LumoImage("synthetic-jpeg")))), displayText = null)
        assertEquals("Snapshot conversation", cache.title(listOf(photo), "Draft", false))
        assertEquals("Screen search", cache.title(listOf(photo), "Draft", true))
        assertEquals("New conversation", cache.title(emptyList(), "", false))
    }

    @Test fun documentOnlyFallbackMatchesExistingAttachmentBehavior() {
        val cache = ChatTitleCache()
        val document = LumoMessage("user", "Hidden document instruction",
            listOf(LumoAttachment("Document", text = "Private reference")), displayText = null)
        assertEquals("Snapshot conversation", cache.title(listOf(document), "", false))
        assertEquals("User's title", cache.title(listOf(document.copy(displayText = "User's title")), "", false))
    }

    @Test fun retainedSourceIsBoundedAndOversizedInputDoesNotKeepThePreviousSource() {
        val cache = ChatTitleCache()
        val limit = ChatTitleCache.MAX_SOURCE_CHARACTERS
        val allowed = "a".repeat(limit)
        assertEquals("a".repeat(80), cache.title(visible(allowed), "", false))
        assertEquals(limit, cache.retainedSourceCharacters)
        val huge = "b".repeat(limit * 16)
        repeat(2) {
            assertEquals("b".repeat(80), cache.title(visible(huge), "", false))
            assertEquals(0, cache.retainedSourceCharacters)
        }
        cache.title(visible("Small"), "", false)
        assertEquals(5, cache.retainedSourceCharacters)
    }

    @Test fun cacheDoesNotRetainMessagesAttachmentsOrBitmaps() {
        val fields = ChatTitleCache::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
        assertTrue(fields.isNotEmpty())
        assertTrue("Only two strings are retained per session", fields.all { it.type == String::class.java })
        assertEquals(2, fields.size)
    }
}
