package com.plasticbuild.ripple

import org.junit.Assert.assertEquals
import org.junit.Test

class CopyClipboardProseTest {
    private val wrapped = "Touch and hold the Home button or the navigation handle to\nsearch using the content on your screen."

    @Test fun windowsLineEndingsPreserveParagraphsAndTabs() {
        val windows = wrapped.replace("\n", "\r\n") + "\r\n\r\nNext paragraph."
        assertEquals(wrapped.replace('\n', ' ') + "\r\n\r\nNext paragraph.", CopyClipboardProse.reflow(windows))
        val table = "Part\tCount\r\nMaple\t12"
        assertEquals(table, CopyClipboardProse.reflow(table))
    }

    @Test fun joinsTheWrapObservedOnThePhone() {
        assertEquals(wrapped.replace('\n', ' '), CopyClipboardProse.reflow(wrapped))
    }

    @Test fun preservesParagraphBoundariesAndSentenceBreaks() {
        val value = "$wrapped\n\nChoose a different setting.\ncheck the result."
        assertEquals(wrapped.replace('\n', ' ') + "\n\nChoose a different setting.\ncheck the result.", CopyClipboardProse.reflow(value))
    }

    @Test fun preservesResourceNamesThatEndInAConnective() {
        listOf("https://docs.example.org/guides/how-to", "docs.example.org/reference/and",
            "D:\\Documents\\Guides\\Where to", "https://example.org/where?path=to").forEach { resource ->
            val source = resource + "\nnext section"
            assertEquals(source, CopyClipboardProse.reflow(source))
        }
    }

    @Test fun keepsStandaloneDomainsAndEmailAddressesOnTheirOwnLine() {
        val lead = "For a full copy of the guide go to"
        listOf("docs.example.org", "docs.example.org/index.html", "contact.name@example.org").forEach { address ->
            val source = lead + "\r\n" + address
            assertEquals(source, CopyClipboardProse.reflow(source))
        }
    }

    @Test fun preservesCodeAndListLayoutsEvenWithSoftWrapLikeWords() {
        listOf("SELECT customer_id, total_price FROM\norders",
            "a) Touch and hold the navigation handle to\nsearch this screen.",
            "(b) Touch and hold the navigation handle to\nsearch this screen.",
            "1. Touch and hold the navigation handle to\nsearch this screen.",
            "one\r\n" + wrapped, "one\r" + wrapped, "    " + wrapped,
            "~~~text\n" + wrapped + "\n~~~").forEach { source ->
            assertEquals(source, CopyClipboardProse.reflow(source))
        }
    }

    @Test fun keepsNaturalLineWrapsBeforeNormalPunctuation() {
        val lead = "Choose a clear phrase and touch the"
        for (ending in listOf("screen.", "button, then continue.", "screen. Continue to the next step.")) {
            assertEquals("$lead $ending", CopyClipboardProse.reflow("$lead\n$ending"))
        }
    }

    @Test fun preservesStructuredAndAmbiguousText() {
        listOf(
            "\u2022 One long line of explanatory prose to\ncontinue the first step.",
            "Item\tCount\nMaple\t12\nCedar\t34",
            "An isolated heading\nsearch using the content on your screen.",
            "public void prepare() {\nreturn;",
            "Touch and hold the Home button or the navigation handle to\nSearch from a different screen.",
            "Package tracking number\n9405 1234 5678 9012 3456 79"
        ).forEach { assertEquals(it, CopyClipboardProse.reflow(it)) }
    }
}
