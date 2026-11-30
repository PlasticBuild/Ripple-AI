package com.plasticbuild.ripple.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.*
import org.junit.Test
import com.plasticbuild.ripple.ThemeStyle

class InterfaceMaterialTest {
    @Test fun bodiesKeepOpaqueForegroundReadableOverBrightAndDarkCaptures() {
        for (style in listOf(ThemeStyle.PRISMATIC, ThemeStyle.MINERAL, ThemeStyle.GRAPHITE, ThemeStyle.PAPER)) {
            for (dark in listOf(false, true)) {
                val text = if (dark) Color(0xffeeeeee) else Color(0xff202020)
                val surface = if (dark) Color(0xff161b18) else Color(0xfff2f7f2)
                for (prominence in InterfaceProminence.entries) for (pressed in listOf(false, true)) {
                    val palette = interfaceMaterialPalette(style,prominence,pressed,surface,Color(0xff37ac73),
                        Color(0xff84a099),Color(0xff9588bf),Color.Gray,dark)
                    for (backdrop in listOf(Color.White,Color.Black)) {
                        val background = palette.body.compositeOver(backdrop)
                        val light = maxOf(text.luminance(),background.luminance())
                        val dim = minOf(text.luminance(),background.luminance())
                        assertTrue("$style $dark $prominence $pressed $backdrop",(light+.05f)/(dim+.05f)>=4.5f)
                    }
                }
            }
        }
    }

    @Test fun newMaterialsKeepSelectedAndPressedSurfacesOpaqueWithoutSpectralEdges() {
        for (style in listOf(ThemeStyle.GRAPHITE, ThemeStyle.PAPER)) for (prominence in InterfaceProminence.entries) {
            val palette = interfaceMaterialPalette(style, prominence, true, Color(0xfff2f7f2),
                Color(0xff286947), Color.Green, Color.Blue, Color.Gray, false)
            assertTrue(listOf(palette.top, palette.body, palette.bottom).all { it.alpha == 1f })
            assertEquals(0f, palette.secondaryRim.alpha, 0f)
            assertEquals(0f, palette.tertiaryRim.alpha, 0f)
        }
    }

    @Test fun graphiteIdleKeepsItsSuppliedSurfaceAndOnlyInteractionAddsAccentFeedback() {
        val surface = Color(0xffeeeeef)
        fun material(prominence: InterfaceProminence, pressed: Boolean) = interfaceMaterialPalette(
            ThemeStyle.GRAPHITE, prominence, pressed, surface, Color(0xff286947),
            Color.Green, Color.Blue, Color.Gray, false)
        val idle = material(InterfaceProminence.CONTROL, false)
        assertEquals(surface, idle.body)
        assertEquals(idle.body, idle.top)
        assertEquals(idle.body, idle.bottom)
        assertNotEquals(idle.body, material(InterfaceProminence.CONTROL, true).body)
        assertNotEquals(idle.body, material(InterfaceProminence.ACTIVE, false).body)
    }

    @Test fun graphiteStructuralKeylinesAreSolidAndMeetContrastAcrossActualInteractionBodies() {
        val surfaces = listOf(Color.White, Color(0xfff2f7f2), Color(0xff777777), Color(0xff161b18), Color.Black)
        val accents = listOf(Color.White, Color.Black, Color.Red, Color.Green, Color.Blue,
            Color.Cyan, Color.Magenta, Color.Yellow, Color(0xff777777))
        val outlines = listOf(Color.Transparent, Color.Gray.copy(alpha = .12f), Color.White, Color.Black)
        fun contrast(a: Color, b: Color) = (maxOf(a.luminance(), b.luminance()) + .05f) /
            (minOf(a.luminance(), b.luminance()) + .05f)
        for (surface in surfaces) for (accent in accents) for (outline in outlines)
            for (prominence in InterfaceProminence.entries) for (pressed in listOf(false, true)) {
                val palette = interfaceMaterialPalette(ThemeStyle.GRAPHITE, prominence, pressed, surface,
                    accent, Color.Green, Color.Blue, outline, surface.luminance() < .35f)
                assertEquals(1f, palette.outline.alpha, 0f)
                assertTrue("Graphite keyline must separate its actual body", contrast(palette.outline, palette.body) >= 3f)
                if ((prominence == InterfaceProminence.ACTIVE || pressed) && contrast(accent, palette.body) >= 3.001f)
                    assertEquals("A sufficiently contrasting interaction accent is retained", accent.toArgb(), palette.outline.toArgb())
            }
    }

    @Test fun mineralRemainsMatteAndUsesTheSuppliedNeutralAndAccentPalette() {
        val warm = interfaceMaterialPalette(ThemeStyle.MINERAL,InterfaceProminence.ACTIVE,false,
            Color(0xfff8eee5),Color(0xff866033),Color.Green,Color.Blue,Color.Gray,false)
        val cool = interfaceMaterialPalette(ThemeStyle.MINERAL,InterfaceProminence.ACTIVE,false,
            Color(0xffe8f0f8),Color(0xff235e86),Color.Green,Color.Blue,Color.Gray,false)
        assertEquals(1f,warm.body.alpha,0f);assertEquals(warm.body,warm.top);assertEquals(warm.body,warm.bottom)
        assertEquals(0f,warm.secondaryRim.alpha,0f);assertEquals(0f,warm.tertiaryRim.alpha,0f)
        assertNotEquals(warm.body,cool.body)
    }

    @Test fun opticalEdgesBorrowBothMaterialYouAccentRolesRatherThanFixedHues() {
        val secondary=Color(0xffb36329);val tertiary=Color(0xff59825c)
        val palette=interfaceMaterialPalette(ThemeStyle.PRISMATIC,InterfaceProminence.CONTROL,false,
            Color(0xfff9f6ef),Color(0xff89572b),secondary,tertiary,Color.Gray,false)
        assertEquals(secondary,palette.secondaryRim.copy(alpha=1f))
        assertEquals(tertiary,palette.tertiaryRim.copy(alpha=1f))
        assertTrue(palette.secondaryRim.alpha<.6f);assertTrue(palette.tertiaryRim.alpha<.6f)
    }

    @Test fun sculptedReadingSurfacesKeepContrastAcrossEveryBodyGradientStop() {
        for (dark in listOf(false, true)) {
            val ink = if (dark) Color(0xffeeeeee) else Color(0xff202020)
            val surface = if (dark) Color(0xff161b18) else Color(0xfff2f7f2)
            for (prominence in listOf(InterfaceProminence.CONTENT, InterfaceProminence.PANEL)) {
                val palette = interfaceMaterialPalette(ThemeStyle.PRISMATIC, prominence, false, surface,
                    Color(0xff37ac73), Color(0xff84a099), Color(0xff9588bf), Color.Gray, dark)
                for (stop in listOf(palette.top, palette.body, palette.bottom)) for (capture in listOf(Color.White, Color.Black)) {
                    val backdrop = stop.compositeOver(capture)
                    val contrast = (maxOf(ink.luminance(), backdrop.luminance()) + .05f) / (minOf(ink.luminance(), backdrop.luminance()) + .05f)
                    assertTrue("$dark $prominence $capture $stop", contrast >= 4.5f)
                }
            }
        }
    }

    @Test fun neutralGlassDockRetainsDynamicAccentAndChoosesReadableInkForBothRaisedAndRestingBodies() {
        val surfaces = listOf(Color.Black, Color(0xff161b20), Color(0xff777777), Color(0xffeef2f6), Color.White)
        val accents = listOf(Color(0xffe63946), Color(0xff37ac73), Color(0xff357bea))
        for (surface in surfaces) for (accent in accents) for (preferred in listOf(Color.Black, Color.White, Color.Gray)) {
            val dock = glassDockColors(surface, accent, preferred)
            assertEquals(1f, dock.body.alpha, 0f)
            for (backing in listOf(dock.body, dock.lens)) {
                val contrast = (maxOf(dock.ink.luminance(), backing.luminance()) + .05f) /
                    (minOf(dock.ink.luminance(), backing.luminance()) + .05f)
                assertTrue("$surface $accent $preferred", contrast >= 4.5f)
            }
        }
        assertNotEquals(glassDockColors(Color(0xff161b20), accents[0], Color.White).body,
            glassDockColors(Color(0xff161b20), accents[1], Color.White).body)
        assertEquals(Color.White, glassDockColors(Color(0xff161b20), accents[1], Color.White).ink)
        assertEquals(Color.Black, glassDockColors(Color.White, accents[1], Color.Black).ink)
    }
}
