package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Synthetic cached pixels only: no transport, permission changes, models or history writes. */
@RunWith(AndroidJUnit4::class)
class VisualAppearanceCarouselInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val owned = mutableListOf<LumoAttachment>()
    @After fun clean() { owned.forEach(LumoAttachment::discard) }
    private fun attachment(unavailableSearxng: Boolean = false, sources: List<OnlineSource> = VisualAppearanceCard.SOURCES): LumoAttachment = runBlocking {
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        val jpeg = try { ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it); Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) } }
            finally { bitmap.recycle() }
        val report = VisualAppearanceLookup.Report("silver fox", sources.map { source ->
            val resultUrl = when (source) {
                OnlineSource.BRAVE -> "https://search.brave.com/images?q=silver+fox"
                OnlineSource.DUCKDUCKGO -> "https://duckduckgo.com/?q=silver+fox&ia=images"
                OnlineSource.SEARXNG -> "https://search.example.com/search?q=silver+fox&categories=images"
                else -> "https://www.google.com/search?q=silver+fox&tbm=isch"
            }
            val unavailable = unavailableSearxng && source == OnlineSource.SEARXNG
            VisualAppearanceLookup.SourceResult(source, resultUrl, "Silver fox photograph", "https://photos.example.com/fox", "https://photos.example.com/fox.jpg",
                if (unavailable) null else jpeg, if (unavailable) "SearXNG is disabled." else "", !unavailable)
        })
        VisualAppearanceCard.attachment(report).also(owned::add)
    }
    @Test fun aSingleSelectedSourceShowsItsPhotoWithoutArrowsOrCounter() {
        val attachment = attachment(sources = listOf(OnlineSource.GOOGLE))
        compose.setContent { MaterialTheme { VisualAppearanceCarousel(attachment, Color.Black) {} } }
        compose.onNodeWithText("Google Images").assertIsDisplayed()
        compose.onNodeWithTag("appearance-photo").assertIsDisplayed()
        compose.onNodeWithTag("appearance-navigation").assertDoesNotExist()
        compose.onNodeWithTag("appearance-previous").assertDoesNotExist()
        compose.onNodeWithTag("appearance-next").assertDoesNotExist()
        compose.onNodeWithTag("appearance-counter").assertDoesNotExist()
    }
    @Test fun twoSelectedSourcesNavigateDirectlyWithoutAnUnselectedSlot() {
        val attachment = attachment(sources = listOf(OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE))
        compose.setContent { MaterialTheme { VisualAppearanceCarousel(attachment, Color.Black) {} } }
        compose.onNodeWithTag("appearance-counter").assertTextEquals("1 / 2")
        compose.onNodeWithTag("appearance-next").performClick()
        compose.onNodeWithText("Google Images").assertIsDisplayed()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("2 / 2")
        compose.onNodeWithTag("appearance-next").assertIsNotEnabled()
        compose.onNodeWithText("SearXNG").assertDoesNotExist()
    }
    @Test fun arrowsBelowPhotoVisitAllFourSourcesWithAccessibleBoundaryStates() {
        val attachment = attachment()
        compose.setContent { MaterialTheme { VisualAppearanceCarousel(attachment, Color.Black) {} } }
        compose.onNodeWithText("SearXNG").assertIsDisplayed()
        compose.onNodeWithTag("appearance-photo").assertIsDisplayed()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("1 / 4")
        compose.onNodeWithTag("appearance-previous").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Next image source").performClick()
        compose.onNodeWithText("Brave Images").assertIsDisplayed()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("2 / 4")
        compose.onNodeWithTag("appearance-next").performClick()
        compose.onNodeWithText("DuckDuckGo").assertIsDisplayed()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("3 / 4")
        compose.onNodeWithTag("appearance-next").performClick()
        compose.onNodeWithText("Google Images").assertIsDisplayed()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("4 / 4")
        compose.onNodeWithTag("appearance-next").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous image source").performClick()
        compose.onNodeWithText("DuckDuckGo").assertIsDisplayed()
        val photo = compose.onNodeWithTag("appearance-photo-panel").fetchSemanticsNode().boundsInRoot
        val arrows = compose.onNodeWithTag("appearance-navigation").fetchSemanticsNode().boundsInRoot
        assertTrue(arrows.top >= photo.bottom)
    }
    @Test fun unavailableSourceStaysNavigableAndAttributionOpensOnlyOnClick() {
        val attachment = attachment(true)
        val opened = mutableListOf<String>()
        compose.setContent { MaterialTheme { VisualAppearanceCarousel(attachment, Color.Black, opened::add) } }
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        compose.onNodeWithText("Brave Images").assertIsDisplayed()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("2 / 4")
        compose.onNodeWithTag("appearance-attribution").performClick()
        compose.runOnIdle { assertEquals(listOf("https://photos.example.com/fox"), opened) }
        compose.onNodeWithTag("appearance-previous").performClick()
        compose.onNodeWithText("SearXNG").assertIsDisplayed()
        compose.onNodeWithTag("appearance-unavailable").assertIsDisplayed()
        compose.onNodeWithText("SearXNG is disabled.").assertIsDisplayed()
        compose.onNodeWithTag("appearance-photo").assertDoesNotExist()
        compose.onNodeWithTag("appearance-attribution").assertDoesNotExist()
        compose.onNodeWithTag("appearance-search-link").assertIsNotEnabled()
        compose.onNodeWithTag("appearance-next").performClick()
        compose.onNodeWithText("Brave Images").assertIsDisplayed()
        compose.onNodeWithTag("appearance-photo").assertIsDisplayed()
        compose.onNodeWithTag("appearance-next").performClick()
        compose.onNodeWithText("DuckDuckGo").assertIsDisplayed()
        compose.onNodeWithTag("appearance-next").performClick()
        compose.onNodeWithText("Google Images").assertIsDisplayed()
    }
    @Test fun narrowLargeFontCardKeepsSourceControlsInsideAvailableWidth() {
        val attachment = attachment()
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                Box(Modifier.width(240.dp).verticalScroll(rememberScrollState())) { VisualAppearanceCarousel(attachment, Color.Black) {} }
            }
        } }
        compose.onNodeWithTag("appearance-next").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("appearance-counter").assertTextEquals("2 / 4")
        compose.onNodeWithTag("appearance-previous").assertIsDisplayed()
        compose.onNodeWithTag("appearance-attribution").performScrollTo().assertIsDisplayed()
        val card = compose.onNodeWithTag("appearance-carousel").fetchSemanticsNode().boundsInRoot
        val controls = compose.onNodeWithTag("appearance-navigation").fetchSemanticsNode().boundsInRoot
        assertTrue(controls.left >= card.left && controls.right <= card.right)
    }
}
