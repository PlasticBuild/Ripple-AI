package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NearbySearchAssistTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private fun user(value:String)=LumoMessage("user",value)
    @Before fun reset() { app.getSharedPreferences("circle_custom",0).edit().clear().commit() }
    @Test fun onlyNamedSourceNearbyPlaceQueriesNeedDeviceContext() {
        val question=user("Where is the nearest Dunkin?")
        assertEquals(question.text,NearbySearchAssist.localQuery(listOf(question,user("Try Google"))))
        assertEquals("nearest Dunkin",NearbySearchAssist.localQuery(listOf(user("Use Brave to find nearest Dunkin"))))
        listOf("Use Google to find Dunkin in Boston","Check Google for the nearest Dunkin in Boston",
            "Where is the nearest Dunkin?","Use Google to find nearest prime number",
            "Don't use Google to find nearest Dunkin","\"Use Google to find nearest Dunkin\"").forEach {
            assertNull(it,NearbySearchAssist.localQuery(listOf(user(it))))
        }
        assertNull(NearbySearchAssist.localQuery(listOf(LumoMessage("user","Use Google to find nearest Dunkin",displayText=null))))
        assertNull(NearbySearchAssist.localQuery(listOf(LumoMessage("assistant","Use Google to find nearest Dunkin"))))
    }
    @Test fun namedSourceReceivesOnlyRoundedApprovedArea() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        var fixes=0; var approvals=0
        val result=NearbySearchAssist.prepare(app,"nearest Dunkin",OnlineSource.GOOGLE,
            authorize={ approvals++; assertTrue(it.contains("Google")); assertTrue(it.contains("selected online assistant")); true },
            locate={ fixes++; 42.361234 to -71.061234 })
        assertEquals("nearest Dunkin near 42.36,-71.06",result.query)
        assertTrue(result.reference.contains("Google")); assertFalse(result.reference.contains("42.361234"))
        assertFalse(result.reference.contains("-71.061234")); assertEquals(1,fixes); assertEquals(1,approvals)
    }
    @Test fun localOnlyDisabledSourceAndRefusalStopBeforeGPS() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        ChatRoutingSettings.setLocalOnly(app,true)
        assertTrue(runCatching { NearbySearchAssist.prepare(app,"nearest Dunkin",OnlineSource.GOOGLE,
            authorize={ fail("No permission request");true },locate={ error("No fix") }) }.exceptionOrNull() is IOException)
        ChatRoutingSettings.setLocalOnly(app,false); OnlineSourceSettings.setEnabled(app,OnlineSource.GOOGLE,false)
        assertTrue(runCatching { NearbySearchAssist.prepare(app,"nearest Dunkin",OnlineSource.GOOGLE,
            authorize={ fail("No permission request");true },locate={ error("No fix") }) }.exceptionOrNull() is IOException)
        OnlineSourceSettings.setEnabled(app,OnlineSource.GOOGLE,true)
        assertTrue(runCatching { NearbySearchAssist.prepare(app,"nearest Dunkin",OnlineSource.GOOGLE,
            authorize={ false },locate={ error("No fix") }) }.exceptionOrNull() is IOException)
    }
    @Test fun revokedSourceWhileConsentIsOpenCannotReadLocation() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        var approvals = 0
        assertTrue(runCatching { NearbySearchAssist.prepare(app,"nearest Dunkin",OnlineSource.GOOGLE,
            authorize={ approvals++; OnlineSourceSettings.setEnabled(app,OnlineSource.GOOGLE,false); true },
            locate={ error("No fix after revocation") }) }.exceptionOrNull() is IOException)
        assertEquals(1, approvals)
    }
    @Test fun directOnlineAndLocalHelperUseTheSameExactSourceAndRetainFinalContext() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        for(phase in listOf(AssistantHelpPhase.ANSWER,AssistantHelpPhase.HELPER)) {
            val history=listOf(user("Use Google to find nearest Dunkin")); var searches=0; val tools=mutableListOf<String>()
            val request=AssistantHelpInvocation(ChatProvider.LUMO,history,"Prompt",false,false,phase)
            val result=AssistantOnlineTools.prepare(app,history,request,{ true },{}, { tools+=it },
                weather={ _,_->error("No weather tool") },
                nearby={ query,source->assertEquals(OnlineSource.GOOGLE,source);NearbySearchContext("$query near 42.36,-71.06"," Approved approximate location.") },
                search={ query,source->searches++;assertEquals("nearest Dunkin near 42.36,-71.06",query);assertEquals(OnlineSource.GOOGLE,source)
                    OnlineSearchReport(emptyList(),listOf(OnlineSearchAttempt(OnlineSource.GOOGLE,0,10))) })
            assertEquals(1,searches);assertFalse(result.allowWebSearch);assertEquals(listOf("Location","Google"),tools)
            assertTrue(result.forFinal(request.copy(phase=AssistantHelpPhase.FINAL)).prompt.contains("Approved approximate location"))
        }
    }
    @Test fun voiceSearchRetainsTheOriginalOnlineCommandAndLocationContext() {
        assertNull(AssistantSearchRequest.forHandoff("Search Google for nearest Dunkin",emptyList()))
        assertNull(AssistantSearchRequest.forHandoff("Search Google for Dunkin in Boston",emptyList()))
        val submitted = listOf(user("Search Google for Dunkin in Boston"))
        assertEquals("Dunkin in Boston", OnlineLookupIntent.task(submitted))
        assertEquals(OnlineSource.GOOGLE, OnlineLookupIntent.preferredSource(submitted))
        assertNull(NearbySearchAssist.localQuery(submitted))
    }
}
