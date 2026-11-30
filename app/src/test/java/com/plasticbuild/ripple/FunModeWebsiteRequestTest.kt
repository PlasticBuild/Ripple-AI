package com.plasticbuild.ripple

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo

/** Production provider dispatch with fake visible-page capabilities; no browser or network request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FunModeWebsiteRequestTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val style = FunModePrompt.finalAnswerStyle(FunMode.JOHN_JOHN)
    private val history = listOf(
        LumoMessage("user", "RAW_EARLIER_SECRET", displayText = "Earlier visible question"),
        LumoMessage("assistant", "RAW_REPLY_SECRET", displayText = "Earlier visible answer"),
        LumoMessage("user", "RAW_LATEST_SECRET", displayText = "Visible latest question"),
    )

    @Before fun prepare() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val connected = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowOf(manager).setActiveNetworkInfo(connected)
        val caps = NetworkCapabilities()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
        runBlocking { ProviderRegistry.refresh(app) }
    }

    @Test fun bravePrimaryCarriesStyleWithoutLeakingSystemPromptOrChangingVisibleQuery() = runBlocking {
        var seenStyle: String? = null
        val transport = BraveWebsiteRequests { query, visible, purpose, recheck ->
            recheck()
            assertEquals("Visible latest question", query)
            assertEquals(listOf("Earlier visible question", "Earlier visible answer"), visible.map { it.text })
            assertEquals(BraveWebsitePurpose.ANSWER, purpose)
            seenStyle = currentCoroutineContext()[WebsiteFinalAnswerStyle]?.text
            BraveWebsiteReply("Synthetic Brave answer", emptyList())
        }
        val hidden = LumoMessage("system", "HIDDEN_HISTORY_SECRET", displayText = null)
        val answer = withContext(transport) {
            ChatProviders.complete(ChatProvider.BRAVE, app, listOf(hidden) + history, "APP_SYSTEM_PROMPT_SECRET",
                visualSearchPrompt = false, finalAnswerStyle = style, update = {})
        }
        assertEquals("Synthetic Brave answer", answer)
        assertEquals(style, seenStyle)
        assertFalse(seenStyle.orEmpty().contains("SECRET"))
        assertEquals("RAW_LATEST_SECRET", history.last().text)
        assertEquals("Visible latest question", history.last().displayText)
    }

    @Test fun googlePrimaryCarriesStyleSeparatelyFromCanonicalVisibleHistory() = runBlocking {
        var seenStyle: String? = null
        val transport = GoogleWebsiteRequests { outgoing, _, recheck ->
            recheck()
            assertEquals(listOf("Earlier visible question", "Earlier visible answer", "Visible latest question"), outgoing.map { it.text })
            assertFalse(outgoing.any { it.text.contains("SECRET") })
            seenStyle = currentCoroutineContext()[WebsiteFinalAnswerStyle]?.text
            GoogleWebsiteReply("Synthetic Google answer", emptyList())
        }
        val answer = withContext(transport) {
            ChatProviders.complete(ChatProvider.GOOGLE, app, history, "APP_SYSTEM_PROMPT_SECRET",
                visualSearchPrompt = false, finalAnswerStyle = style, update = {})
        }
        assertEquals("Synthetic Google answer", answer)
        assertEquals(style, seenStyle)
        assertFalse(seenStyle.orEmpty().contains("SECRET"))
        assertEquals("RAW_LATEST_SECRET", history.last().text)
        assertEquals("Visible latest question", history.last().displayText)
    }

    @Test fun duckPrimaryCarriesStyleSeparatelyFromCanonicalVisibleHistory() = runBlocking {
        var seenStyle: String? = null
        val transport = DuckAiWebsiteRequests(
            projection = { input, _ -> DuckAiWebsiteInput.visible(input) },
        ) { outgoing, _, recheck, photo ->
            recheck()
            assertNull(photo)
            assertEquals(listOf("Earlier visible question", "Earlier visible answer", "Visible latest question"), outgoing.map { it.text })
            assertFalse(outgoing.any { it.text.contains("SECRET") })
            seenStyle = currentCoroutineContext()[WebsiteFinalAnswerStyle]?.text
            DuckAiWebsiteReply("Synthetic Duck answer")
        }
        val answer = withContext(transport) {
            ChatProviders.complete(ChatProvider.DUCK, app, history, "APP_SYSTEM_PROMPT_SECRET",
                visualSearchPrompt = false, finalAnswerStyle = style, update = {})
        }
        assertEquals("Synthetic Duck answer", answer)
        assertEquals(style, seenStyle)
        assertFalse(seenStyle.orEmpty().contains("SECRET"))
        assertEquals("RAW_LATEST_SECRET", history.last().text)
        assertEquals("Visible latest question", history.last().displayText)
    }

    @Test fun braveTranslationNeverInheritsAnAnswerStyle() = runBlocking {
        var seenStyle: String? = null
        val transport = BraveWebsiteRequests { query, _, purpose, _ ->
            assertEquals("Visible latest question", query)
            assertEquals(BraveWebsitePurpose.TRANSLATION, purpose)
            seenStyle = currentCoroutineContext()[WebsiteFinalAnswerStyle]?.text
            BraveWebsiteReply("Synthetic exact translation", emptyList())
        }
        val answer = withContext(transport) {
            BraveWebsiteNative.complete(app, listOf(history.last()), BraveWebsitePurpose.TRANSLATION,
                {}, null, {}, finalAnswerStyle = style)
        }
        assertEquals("Synthetic exact translation", answer)
        assertEquals("", seenStyle)
    }
}
