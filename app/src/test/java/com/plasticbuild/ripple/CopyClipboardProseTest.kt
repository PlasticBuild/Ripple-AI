package com.plasticbuild.ripple

import org.junit.Assert.assertEquals
import org.junit.Test

class CopyClipboardProseTest {
    private val wrapped = "Touch and hold the Home button or the navigation handle to\nsearch using the content on your screen."

    @Test fun joinsTheWrapObservedOnThePhone() {
        assertEquals(wrapped.replace('\n', ' '), CopyClipboardProse.reflow(wrapped))
    }

    @Test fun preservesParagraphBoundariesAndSentenceBreaks() {
        val value = "$wrapped\n\nChoose a different setting.\ncheck the result."
        assertEquals(wrapped.replace('\n', ' ') + "\n\nChoose a different setting.\ncheck the result.", CopyClipboardProse.reflow(value))
    }

    @Test fun preservesStructuredAndAmbiguousText() {
        listOf(
            "\u2022 One long line of explanatory prose to\ncontinue the first step.",
            "Item\tCount\nMaple\t12\nCedar\t34",
            "An isolated heading\nsearch using the content on your screen.",
            "public void prepare() {\nreturn;",
            "Touch and hold the Home button or the navigation handle to\nSearch from a different screen.",
            "Package tracking number\n9405 5301 0935 5616 9698 28"
        ).forEach { assertEquals(it, CopyClipboardProse.reflow(it)) }
    }
}
