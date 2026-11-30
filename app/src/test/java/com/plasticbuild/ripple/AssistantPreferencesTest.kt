package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import java.net.URI
import java.net.URLDecoder
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantPreferencesTest {
    private lateinit var context: Context
    private fun prefs() = context.getSharedPreferences("circle_custom", 0)
    @Before fun setUp() {
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startActivity(intent: Intent) { throw AssertionError("Preferences and routing must not launch anything") }
        }
        prefs().edit().clear().commit()
        context.getSharedPreferences("ui_prefs", 0).edit().clear().commit()
    }

    @Test fun defaultsAreLocalAndReadsDoNotMaterializePreferences() {
        assertTrue(AssistantPreferences.voiceOnLaunch(context))
        assertTrue(AssistantPreferences.speakReplies(context))
        assertTrue(AssistantPreferences.phoneActionsEnabled(context))
        assertEquals("local", AssistantPreferences.searchTarget(context))
        assertEquals("local", AssistantPreferences.allowedSearchTarget(context))
        assertEquals(listOf("local", "lumo", "ask_brave"), AssistantPreferences.availableSearchTargets(context).map { it.key })
        assertTrue(prefs().all.isEmpty())
    }

    @Test fun togglesPersistExplicitFalseWithoutChangingOtherChoices() {
        prefs().edit().putString("home_chat_provider", "my_custom_provider").commit()
        AssistantPreferences.setVoiceOnLaunch(context, false)
        AssistantPreferences.setSpeakReplies(context, false)
        AssistantPreferences.setPhoneActionsEnabled(context, false)
        assertFalse(AssistantPreferences.voiceOnLaunch(context))
        assertFalse(AssistantPreferences.speakReplies(context))
        assertFalse(AssistantPreferences.phoneActionsEnabled(context))
        assertEquals("my_custom_provider", prefs().getString("home_chat_provider", null))
        assertFalse(prefs().contains(AssistantPreferences.SEARCH_KEY))
    }

    @Test fun localSearchDoesNotRequireVisibleLocalEngineTabOrInstalledModel() {
        prefs().edit().putBoolean("engine_enabled_Local AI", false).commit()
        assertTrue(AssistantPreferences.setSearchTarget(context, "local"))
        assertEquals("local", AssistantPreferences.allowedSearchTarget(context))
        val route = AssistantSearchRouting.resolve(context, AssistantSearchRequest("What is a quasar?"))
        assertEquals("local", route.target)
        assertNull(route.blockedReason)
        assertNull(route.webUrl)
    }

    @Test fun disabledOrUnsupportedSearchDestinationsCannotBeSelected() {
        assertFalse(AssistantPreferences.setSearchTarget(context, "bing"))
        assertFalse(AssistantPreferences.setSearchTarget(context, "tineye"))
        assertFalse(AssistantPreferences.setSearchTarget(context, "https://untrusted.example"))
        assertFalse(prefs().contains(AssistantPreferences.SEARCH_KEY))
        prefs().edit().putBoolean("engine_enabled_Bing", true).commit()
        assertFalse(AssistantPreferences.setSearchTarget(context, "bing"))
        assertFalse(AssistantPreferences.availableSearchTargets(context).any { it.key == "bing" })
    }

    @Test fun settingSearchTargetDoesNotChangeChatSelectionOrEngineOrder() {
        prefs().edit().putBoolean("engine_enabled_Google", true).commit()
        prefs().edit().putString("home_chat_provider", "local").commit()
        context.getSharedPreferences("ui_prefs", 0).edit().putString("search_engine_order", "Lumo,TinEye,Google").commit()
        assertTrue(AssistantPreferences.setSearchTarget(context, "google"))
        assertEquals("local", prefs().getString("home_chat_provider", null))
        assertEquals("Lumo,TinEye,Google", context.getSharedPreferences("ui_prefs", 0).getString("search_engine_order", null))
        assertTrue(prefs().getBoolean("engine_enabled_Google", false))
    }

    @Test fun localOnlyKeepsExplicitOnlineSearchChoicesForForegroundStaging() {
        prefs().edit().putBoolean("engine_enabled_Google", true).commit()
        assertTrue(AssistantPreferences.setSearchTarget(context, "google"))
        prefs().edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        assertEquals(listOf("local", "google", "lumo", "ask_brave"), AssistantPreferences.availableSearchTargets(context).map { it.key })
        assertEquals("google", AssistantPreferences.searchTarget(context))
        assertEquals("google", AssistantPreferences.allowedSearchTarget(context))
        val route = AssistantSearchRouting.resolve(context, AssistantSearchRequest("weather today"))
        assertEquals("google", route.target)
        assertNull(route.blockedReason)
        assertEquals("https://www.google.com/search?q=weather+today", route.webUrl)
        assertTrue(AssistantPreferences.setSearchTarget(context, "lumo"))
        assertTrue(ChatRoutingSettings.localOnly(context))
        assertFalse(AssistantPreferences.setSearchTarget(context, "bing"))
    }

    @Test fun disablingEngineAfterParsingIsRecheckedBeforeRouting() {
        val request = AssistantSearchRequest.parse("search Google for red pandas")!!
        prefs().edit().putBoolean("engine_enabled_Google", false).commit()
        val blocked = AssistantSearchRouting.resolve(context, request)
        assertNotNull(blocked.blockedReason)
        assertNull(blocked.webUrl)
        assertEquals("local", AssistantPreferences.searchTarget(context))
    }

    @Test fun unknownStoredChoiceIsUnavailableAndNeverSilentlyRerouted() {
        prefs().edit().putString(AssistantPreferences.SEARCH_KEY, "removed_search_engine").commit()
        val route = AssistantSearchRouting.resolve(context, AssistantSearchRequest("hello"))
        assertEquals("removed_search_engine", route.target)
        assertNotNull(route.blockedReason)
        assertNull(route.webUrl)
        assertEquals("removed_search_engine", AssistantPreferences.searchTarget(context))
    }

    @Test fun webSearchContainsOnlyOneEncodedQueryAndNoImageOrConversationFields() {
        prefs().edit().putBoolean("engine_enabled_Google", true).commit()
        val before = prefs().all.toMap()
        val query = "İstanbul cats & dogs? #photo=https://example.test/a.jpg"
        val route = AssistantSearchRouting.resolve(context, AssistantSearchRequest(query, "google"))
        assertNull(route.blockedReason)
        val uri = URI(route.webUrl!!)
        assertEquals("https", uri.scheme)
        assertEquals("www.google.com", uri.host)
        assertEquals("/search", uri.path)
        assertNull(uri.fragment)
        assertEquals(1, uri.rawQuery.split('&').size)
        assertEquals(query, URLDecoder.decode(uri.rawQuery.removePrefix("q="), "UTF-8"))
        assertEquals("local", AssistantPreferences.searchTarget(context))
        assertEquals(before, prefs().all)
    }

    @Test fun lumoSearchProducesOnlyQueryRouteAndDoesNotCreateConversation() {
        val before = prefs().all.toMap()
        val route = AssistantSearchRouting.resolve(context, AssistantSearchRequest("explain eclipses", "lumo"))
        assertEquals("lumo", route.target)
        assertEquals("explain eclipses", route.query)
        assertNull(route.webUrl)
        assertNull(route.blockedReason)
        assertEquals(before, prefs().all)
    }

    @Test fun routeValidatesSearchButtonInputsAsWellAsParsedCommands() {
        prefs().edit().putBoolean("engine_enabled_Google", true).commit()
        for (query in listOf("", "   ", "a\nb", "x".repeat(AssistantSearchRequest.MAX_QUERY_LENGTH + 1))) {
            val route = AssistantSearchRouting.resolve(context, AssistantSearchRequest(query, "google"))
            assertNotNull(route.blockedReason)
            assertNull(route.webUrl)
        }
    }

    @Test fun askBraveProducesOnlyAnExplicitNativeQueryRouteWithoutChangingChatOrPreferences() {
        val before=prefs().all.toMap()
        val route=AssistantSearchRouting.resolve(context,AssistantSearchRequest("Explain eclipses", "ask_brave"))
        assertEquals("ask_brave",route.target); assertEquals("Explain eclipses",route.query)
        assertNull(route.webUrl); assertNull(route.blockedReason); assertEquals(before,prefs().all)
        prefs().edit().putString(AssistantPreferences.SEARCH_KEY,"bing").commit()
        val removed=AssistantSearchRouting.resolve(context,AssistantSearchRequest("Synthetic question"))
        assertEquals("bing",removed.target); assertNotNull(removed.blockedReason); assertNull(removed.webUrl)
    }

}
