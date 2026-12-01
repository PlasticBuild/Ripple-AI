package com.plasticbuild.ripple

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle

/** Google already supplies line boundaries; native list paragraphs would add extra breaks. */
internal fun googleAiMarkdownText(value: String, linkColor: Color, onOpen: (String) -> Unit): AnnotatedString =
    lumoMarkdownText(value, linkColor, onOpen).flatMapAnnotations { annotation ->
        // Keep the original text, emphasis and clickable links, including their exact offsets.
        // Google lists use ordinary line wrapping instead of hanging paragraph indentation.
        if (annotation.item is ParagraphStyle) emptyList() else listOf(annotation)
    }
