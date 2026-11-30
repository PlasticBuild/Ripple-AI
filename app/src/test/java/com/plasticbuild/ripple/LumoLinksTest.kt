package com.plasticbuild.ripple

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.*
import org.junit.Test

class LumoLinksTest {
    @Test fun newestMarkdownReplyHasAnActiveLinkImmediately() {
        val opened=mutableListOf<String>()
        val reply=lumoLinkedText("See [the source](https://example.org/article?q=photo#result).",Color.Blue){opened.add(it)}
        val link=reply.getLinkAnnotations(0,reply.length).single().item as LinkAnnotation.Url
        assertEquals("See the source.",reply.text)
        link.linkInteractionListener!!.onClick(link)
        assertEquals(listOf("https://example.org/article?q=photo#result"),opened)
    }
    @Test fun latestBareUrlKeepsQueryAndDoesNotIncludeSentencePunctuation() {
        var opened:String?=null
        val reply=lumoLinkedText("Result: https://example.org/path?q=one%20two#photo,",Color.Blue){opened=it}
        val link=reply.getLinkAnnotations(0,reply.length).single().item as LinkAnnotation.Url
        link.linkInteractionListener!!.onClick(link)
        assertEquals("https://example.org/path?q=one%20two#photo",opened)
        assertTrue(reply.text.endsWith(","))
    }
}
