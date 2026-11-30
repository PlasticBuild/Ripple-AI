package com.plasticbuild.ripple

import android.content.Intent
import android.graphics.Rect
import com.plasticbuild.ripple.ui.components.TextNode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SmartScanTest {
    private fun nodes(vararg text: String) = text.mapIndexed { index, value -> TextNode("p$index", value, Rect(0, index * 30, 600, index * 30 + 24), emptyList()) }
    @Test fun readsCompleteLinksInsideSentencesWithoutDependingOnWordTokens() {
        val hits = SmartScan.read(nodes("Read https://example.com/help?q=screen, then email support@example.com."))
        assertEquals(setOf("https://example.com/help?q=screen", "mailto:support@example.com"), hits.map { it.uri }.toSet())
    }
    @Test fun repairsOnlyLinkSeparatorsSplitByRecognition() {
        val hits = SmartScan.read(nodes("https : / / example . com / help\nsupport @ example . com"))
        assertEquals(setOf("https://example.com/help", "mailto:support@example.com"), hits.map { it.uri }.toSet())
    }
    @Test fun doesNotInventAWebsiteFromOrdinaryWordsOrBlankContent() {
        assertTrue(SmartScan.read(nodes("Hello World\nThis is a normal sentence.", "")).isEmpty())
    }
    @Test fun separateParagraphsCannotProduceAJoinedLink() {
        assertTrue(SmartScan.read(nodes("https : / /", "example", ". com")).isEmpty())
    }
    @Test fun phonesUseDialActionAndKeepEveryDigit() {
        val hit = SmartScan.read(nodes("Phone: +90 (212) 555 12 34")).single()
        assertEquals("tel:+902125551234", hit.uri)
        assertEquals(Intent.ACTION_DIAL, hit.action)
        assertEquals("+90 (212) 555 12 34", hit.text)
    }
    @Test fun duplicatesAreRemovedAndEmailsDoNotAlsoBecomeWebsiteResults() {
        val hits = SmartScan.read(nodes("help@example.com\nhelp@example.com", "https://example.com\nhttps://example.com"))
        assertEquals(2, hits.size)
        assertEquals(1, hits.count { it.action == Intent.ACTION_SENDTO })
    }
    @Test fun urlParenthesesStayBalancedAndSentencePunctuationIsRemoved() {
        val hits = SmartScan.read(nodes("(https://example.com/wiki/Title_(test))."))
        assertEquals("https://example.com/wiki/Title_(test)", hits.single().uri)
    }
    @Test fun keepsPaymentAddressesAndMultilingualSurroundingText() {
        val hits = SmartScan.read(nodes("Ödeme: plasticbuild@upi\nİletişim: info@example.com"))
        assertTrue(hits.any { it.uri == "upi://pay?pa=plasticbuild%40upi" })
        assertTrue(hits.any { it.uri == "mailto:info@example.com" })
    }
}
