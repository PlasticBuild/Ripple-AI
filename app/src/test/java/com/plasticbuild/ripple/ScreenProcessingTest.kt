package com.plasticbuild.ripple

import android.graphics.*
import android.net.NetworkCapabilities
import android.os.Looper
import com.plasticbuild.ripple.ui.components.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class ScreenProcessingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val image=Bitmap.createBitmap(400,240,Bitmap.Config.ARGB_8888)
    private val nodes=listOf(TextNode("0","sakalı",Rect(10,20,100,60),listOf(Word("sakalı",0,0,6,RectF(10f,20f,100f,60f)))))
    private val processors=mutableListOf<ScreenProcessing>()
    @Before fun reset() { app.getSharedPreferences("circle_custom",0).edit().clear().commit() }
    @After fun close() { processors.forEach{it.close()};Shadows.shadowOf(Looper.getMainLooper()).idle() }
    private fun processor(connected:()->Boolean={true}, read: suspend () -> List<TextNode> = { nodes }, request:suspend(List<TextNode>,Bitmap,String,String)->OnlineScreenResult={input,_,source,target->OnlineScreenResult(input,emptyList(),emptyList(),source,target)}, warm:(android.content.Context,Bitmap)->Unit={_,_->}):ScreenProcessing =
        ScreenProcessing(app,image,read,connected,request,warm).also{processors.add(it)}
    private fun idle() { Shadows.shadowOf(Looper.getMainLooper()).idle() }
    @Test fun privacyUsesLocalResultsWithoutStartingAutomaticOnlineScreenUpload() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        PrivacyProcessingSettings.setEnabled(app,true)
        var uploads=0;var warmed=0
        val p=processor(request={_,_,_,_->uploads++;error("Original screen must stay local")},warm={_,_->warmed++})
        p.start();idle()
        assertEquals(0,uploads);assertEquals(1,warmed)
        assertFalse(p.state.value.copyAssisted);assertFalse(p.state.value.translationAssisted)
        assertTrue(p.state.value.detail.orEmpty().contains("Local description"))
    }
    @Test fun enablingPrivacyCancelsAnAlreadyPreparingScreenUpload() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var cancelled=false;var calls=0
        val p=processor(request={_,_,_,_->calls++;try{awaitCancellation()}finally{cancelled=true}})
        p.start();idle();PrivacyProcessingSettings.setEnabled(app,true);idle()
        assertTrue(cancelled);assertFalse(p.state.value.copyAssisted)
        p.retry();p.refreshNetwork();idle();assertEquals(1,calls)
    }
    @Test fun hiddenCaptureCancelsWarmupAndRequestsWithoutDiscardingReadyResults() {
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        var calls=0;var warmed=0
        val p=processor(request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)},warm={_,_->warmed++})
        p.start();idle()
        val cached=p.result()
        p.pause();p.refreshNetwork();p.retry();idle()
        assertEquals(1,calls);assertSame(cached,p.result())
        p.resume();idle()
        assertEquals(1,calls);assertEquals(1,warmed);assertSame(cached,p.result())
    }
    @Test fun hiddenCaptureCannotStartTranslationWarmupAfterOcrCompletes() {
        val read=CompletableDeferred<List<TextNode>>();var warmed=0
        val p=processor(read={read.await()},warm={_,_->warmed++})
        p.start();idle();p.pause();read.complete(nodes);idle()
        assertEquals(0,warmed)
        p.resume();idle();assertEquals(1,warmed)
    }
    @Test fun hiddenCaptureCancelsPendingProviderAndResumesOnlyOnReturn() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var calls=0;var cancelled=false
        val p=processor(request={input,_,source,target->
            if(++calls==1)try{awaitCancellation()}finally{cancelled=true}
            OnlineScreenResult(input,emptyList(),emptyList(),source,target)
        })
        p.start();idle();p.pause();idle()
        assertTrue(cancelled);assertFalse(p.state.value.preparing)
        repeat(3){p.refreshNetwork();p.retry();idle()}
        assertEquals(1,calls)
        p.resume();idle();assertEquals(2,calls);assertNotNull(p.result())
    }
    @Test fun existingUsersStayLocalAndDoNotUpload() {
        var calls=0;var warmed=0
        val p=processor(request={_,_,_,_->calls++;error("Upload forbidden")},warm={_,_->warmed++})
        p.start();idle()
        assertEquals(ProcessingMode.LOCAL,p.state.value.preferred)
        assertEquals(0,calls);assertEquals(1,warmed)
    }
    @Test fun onlineStartsAtActivationAndBothCachesSurviveSwitches() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var calls=0;var warmed=0
        val p=processor(request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)},warm={_,_->warmed++})
        p.start();idle()
        assertEquals(1,calls);assertEquals(1,warmed);assertNotNull(p.result())
        repeat(3){p.select(ProcessingMode.LOCAL);p.select(ProcessingMode.ONLINE);idle()}
        assertEquals(1,calls)
    }
    @Test fun noInternetUsesLocalWithoutLosingPreferredOnlineMode() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var connected=false;var calls=0
        val p=processor(connected={connected},request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start();idle();assertFalse(p.state.value.online);assertEquals(0,calls)
        assertEquals(ProcessingMode.ONLINE,p.state.value.preferred)
        connected=true;p.refreshNetwork();idle();assertTrue(p.state.value.online);assertEquals(1,calls)
    }
    @Test fun internetLossCancelsAnUnfinishedUploadAndDoesNotDiscardLocalWords() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var connected=true;var cancelled=false
        val p=processor(connected={connected},request={_,_,_,_->try{awaitCancellation()}finally{cancelled=true}})
        p.start();idle();assertTrue(p.state.value.preparing)
        connected=false;p.refreshNetwork();idle()
        assertTrue(cancelled);assertFalse(p.state.value.online);assertSame(nodes,p.copyNodes(nodes));assertFalse(p.state.value.preparing)
    }
    @Test fun localSwitchCancelsOnlineButKeepsLocalPreparationRunning() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        val read=CompletableDeferred<List<TextNode>>();var warmed=0;var calls=0
        val p=processor(read={read.await()},request={_,_,_,_->calls++;error("No upload")},warm={_,_->warmed++})
        p.start();idle();p.select(ProcessingMode.LOCAL);read.complete(nodes);idle()
        assertEquals(0,calls);assertEquals(1,warmed)
    }
    @Test fun serverFailureFallsBackWithoutAnAutomaticRequestLoop() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var calls=0
        val p=processor(request={_,_,_,_->calls++;throw IOException("Guest limit")})
        p.start();idle();assertNotNull(p.state.value.failure)
        repeat(4){p.refreshNetwork();idle()}
        assertEquals(1,calls);assertSame(nodes,p.copyNodes(nodes))
        p.retry();idle();assertEquals(2,calls)
    }
    @Test fun outputPickerUsesSeparateCachedResults() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        val targets=mutableListOf<String>()
        val p=processor(request={input,_,source,target->targets.add(target);OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start();idle();p.languages("auto","de");idle()
        assertEquals(listOf("en","de"),targets);assertEquals("de",p.currentResult()!!.target)
        p.languages("auto","en");idle();assertEquals(2,targets.size)
    }
    @Test fun closingCaptureCancelsCloudAndRejectsRestarts() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var cancelled=false;var calls=0
        val p=processor(request={_,_,_,_->calls++;try{awaitCancellation()}finally{cancelled=true}})
        p.start();idle();p.close();idle();p.start();p.retry();idle()
        assertTrue(cancelled);assertEquals(1,calls);assertNull(ScreenProcessing.current())
    }
    @Test fun emptyScreenNeverUploadsButRemainsReady() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var calls=0
        val p=processor(read={emptyList()},request={_,_,_,_->calls++;error("Not needed")})
        p.start();idle();assertEquals(0,calls);assertNotNull(p.result())
    }
    @Test fun settingsDefaultsApplyOnlyToTheNextCapture() {
        var calls=0
        val p=processor(request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start();idle()
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.BRAVE);idle()
        p.refreshNetwork(true);p.activateFeature(true);idle()
        assertEquals(ProcessingMode.LOCAL,p.state.value.preferred);assertEquals(0,calls)
        p.selectForFeature(ProcessingMode.LOCAL_AI,true);idle()
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.LOCAL);idle()
        assertEquals(ProcessingMode.LOCAL_AI,p.state.value.preferred)
        p.close();val next=processor();next.start();idle()
        assertEquals(ProcessingMode.ONLINE,next.state.value.preferred)
        next.activateFeature(true);idle();assertEquals(ProcessingMode.LOCAL,next.state.value.preferred)
    }
    @Test fun settingsReenableDoesNotSendUntilCurrentCaptureExplicitlySelectsTheTool() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE);ProcessingSettings.setCopyEnabled(app,false)
        var calls=0
        val p=processor(request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start();idle();assertEquals(0,calls)
        ProcessingSettings.setCopyEnabled(app,true);idle();p.refreshNetwork();idle()
        assertEquals(0,calls);assertFalse(p.state.value.copyAssisted)
        p.selectForFeature(ProcessingMode.ONLINE,false);idle();assertEquals(1,calls)
    }
    @Test fun featureRevocationCancelsImmediatelyAndReenableDoesNotRestart() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var calls=0;var cancelled=false
        val p=processor(request={_,_,_,_->calls++;try{awaitCancellation()}finally{cancelled=true}})
        p.start();idle();assertEquals(1,calls)
        ProcessingSettings.setCopyEnabled(app,false);idle();assertTrue(cancelled);assertFalse(p.state.value.copyAssisted)
        ProcessingSettings.setCopyEnabled(app,true);idle();assertEquals(1,calls)
        p.selectForFeature(ProcessingMode.ONLINE,false);idle();assertEquals(2,calls)
    }
    @Test fun relaxingLocalOnlyDoesNotSendAnExistingCaptureUntilExplicitToolChoice() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE);ChatRoutingSettings.setLocalOnly(app,true)
        var calls=0
        val p=processor(request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start();idle();assertEquals(0,calls)
        ChatRoutingSettings.setLocalOnly(app,false);idle();p.refreshNetwork();idle()
        assertEquals(0,calls);assertFalse(p.state.value.copyAssisted)
        p.selectForFeature(ProcessingMode.ONLINE,false);idle();assertEquals(1,calls)
    }
    @Test fun relaxingPhotoPrivacyDoesNotSendAnExistingCaptureUntilExplicitToolChoice() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE);PrivacyProcessingSettings.setEnabled(app,true)
        var calls=0
        val p=processor(request={input,_,source,target->calls++;OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start();idle();assertEquals(0,calls)
        PrivacyProcessingSettings.setEnabled(app,false);idle();p.refreshNetwork();idle()
        assertEquals(0,calls);assertFalse(p.state.value.copyAssisted)
        p.selectForFeature(ProcessingMode.ONLINE,false);idle();assertEquals(1,calls)
    }
    @Test fun selectedProviderChangesDoNotRetargetAnExistingCapture() {
        val p=processor();p.start();idle()
        val provider=p.state.value.onlineProviderId
        app.getSharedPreferences("circle_custom",0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"synthetic_provider").apply()
        idle();p.refreshNetwork();idle()
        assertEquals(provider,p.state.value.onlineProviderId)
        val next=processor();assertEquals("synthetic_provider",next.state.value.onlineProviderId)
    }
    @Test fun validatedCellularAndWifiCountAsOnlineButCaptivePortalsDoNot() {
        val caps=NetworkCapabilities()
        val shadow=Shadows.shadowOf(caps)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        assertTrue(ProcessingSettings.internetReady(caps))
        shadow.removeTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);shadow.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        assertTrue(ProcessingSettings.internetReady(caps))
        shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertFalse(ProcessingSettings.internetReady(caps));assertFalse(ProcessingSettings.internetReady(null))
    }
    @Test fun inputPreferenceSurvivesOfflineFallbackAndSessionSwitchIsNotSaved() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        val p=processor(connected={false});p.start();idle();p.select(ProcessingMode.LOCAL);idle()
        assertEquals(ProcessingMode.ONLINE,ProcessingSettings.preferred(app))
        assertEquals("Local",p.state.value.label)
    }
    @Test fun bothDisabledAvoidUploadsButKeepLocalModelsPreparing() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        ProcessingSettings.setCopyEnabled(app,false);ProcessingSettings.setTranslationEnabled(app,false)
        var calls=0;var warmed=0
        val p=processor(request={_,_,_,_->calls++;error("Upload forbidden")},warm={_,_->warmed++})
        p.start();idle();p.retry();p.select(ProcessingMode.LOCAL);p.select(ProcessingMode.ONLINE);idle()
        assertEquals(0,calls);assertEquals(1,warmed)
        assertFalse(p.state.value.copyOnline);assertFalse(p.state.value.translationOnline)
        assertSame(nodes,p.copyNodes(nodes));assertFalse(p.state.value.preparing)
    }
    @Test fun disablingBothDuringPreparationCancelsCloudWithoutChangingSessionMode() {
        var cancelled=false
        val p=processor(request={_,_,_,_->try{awaitCancellation()}finally{cancelled=true}})
        p.start();idle();p.select(ProcessingMode.ONLINE);idle()
        ProcessingSettings.setCopyEnabled(app,false);ProcessingSettings.setTranslationEnabled(app,false);idle()
        assertTrue(cancelled);assertFalse(p.state.value.preparing)
        assertEquals(ProcessingMode.ONLINE,p.state.value.preferred)
        assertEquals(ProcessingMode.LOCAL,ProcessingSettings.preferred(app))
    }
    @Test fun copyDisabledStillAllowsTranslationAndHidesCachedCloudCopyWords() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE);ProcessingSettings.setCopyEnabled(app,false)
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val changed=nodes.map{it.copy(fullText="online corrected")};var calls=0
        val p=processor(request={_,_,input,output->calls++;OnlineScreenResult(changed,emptyList(),emptyList(),input,output)})
        p.start();idle()
        assertEquals(1,calls);assertTrue(p.state.value.translationOnline)
        assertFalse(p.state.value.copyOnline);assertSame(nodes,p.copyNodes(nodes))
        assertEquals("Local  ▾",p.control(app).text.toString());assertTrue(p.control(app).isEnabled)
        assertTrue(p.control(app,true).isEnabled)
    }
    @Test fun translationDisabledStillAllowsOnlineCopy() {
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE);ProcessingSettings.setTranslationEnabled(app,false)
        val changed=nodes.map{it.copy(fullText="online corrected")}
        val p=processor(request={_,_,input,output->OnlineScreenResult(changed,emptyList(),emptyList(),input,output)})
        p.start();idle()
        assertSame(changed,p.copyNodes(nodes));assertTrue(p.state.value.copyOnline)
        assertFalse(p.state.value.translationOnline)
        assertEquals("Local  ▾",p.control(app,true).text.toString());assertTrue(p.control(app,true).isEnabled)
    }
    @Test fun disablingTranslationStopsTheSelectedTextLumoPathToo() {
        ProcessingSettings.setTranslationEnabled(app,false)
        val p=processor();p.start();idle();p.select(ProcessingMode.ONLINE);idle()
        var callbacks=0
        val watch=p.observeSelection("translate this",java.util.function.BiConsumer{answer,error->
            callbacks++;assertNull(answer);assertNull(error)
        })
        idle();assertEquals(1,callbacks);watch.close()
    }
    @Test fun reEnabledFeaturesNeedSeparateExplicitChoicesAndUseFreshFeatureFlags() {
        app.getSharedPreferences("circle_custom",0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"synthetic_flags").commit()
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        ProcessingSettings.setCopyEnabled(app,false);ProcessingSettings.setTranslationEnabled(app,false)
        var calls=0
        val flags=mutableListOf<Pair<Boolean,Boolean>>()
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerRequest={id,input,_,source,target,copy,translate,_->
                assertEquals("synthetic_flags",id);calls++;flags+=copy to translate;OnlineScreenResult(input,emptyList(),emptyList(),source,target)
            }).also(processors::add)
        p.start();idle();assertEquals(0,calls)
        ProcessingSettings.setCopyEnabled(app,true);idle();assertEquals(0,calls)
        p.selectForFeature(ProcessingMode.ONLINE,false);idle();assertEquals(1,calls)
        ProcessingSettings.setTranslationEnabled(app,true);idle();assertEquals(1,calls)
        assertTrue(p.state.value.copyOnline);assertFalse(p.state.value.translationOnline)
        p.selectForFeature(ProcessingMode.ONLINE,true);idle();assertEquals(2,calls)
        assertTrue(p.state.value.copyOnline);assertTrue(p.state.value.translationOnline)
        assertEquals(listOf(true to false,true to true),flags)
    }
    @Test fun customProviderDoesNotReceiveCaptureBeforeExplicitFeatureOptIn() {
        app.getSharedPreferences("circle_custom", 0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_private").commit()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        var calls = 0; var legacyCalls = 0
        val p = ScreenProcessing(app, image, { nodes }, { true }, request = { _, _, _, _ -> legacyCalls++; error("Wrong provider") }, warm = { _, _ -> },
            providerRequest = { id, input, _, source, target, copy, translate, localOnly ->
                assertEquals("custom_private", id); assertTrue(copy); assertFalse(translate); assertFalse(localOnly)
                calls++; OnlineScreenResult(input, emptyList(), emptyList(), source, target)
            }).also(processors::add)
        p.start(); idle()
        assertEquals(0, calls); assertFalse(p.state.value.copyAssisted); assertFalse(p.state.value.translationAssisted)
        ProviderPolicy.setCopyTextEnabled(app, "custom_private", true); idle()
        assertEquals(0, calls); assertFalse(p.state.value.copyAssisted)
        p.selectForFeature(ProcessingMode.ONLINE, false); idle()
        assertEquals(1, calls); assertEquals(0, legacyCalls); assertNotNull(p.result())
        ProviderPolicy.setCopyTextEnabled(app, "custom_private", false); idle()
        assertSame(nodes, p.copyNodes(nodes)); assertFalse(p.state.value.copyAssisted)
    }
    @Test fun savedCustomProviderChangeKeepsCurrentWorkAndOnlyNewCaptureUsesNewProvider() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_a").commit()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        ProviderPolicy.setCopyTextEnabled(app, "custom_a", true); ProviderPolicy.setCopyTextEnabled(app, "custom_b", true)
        var cancelled = false; val calls = mutableListOf<String>()
        val p = ScreenProcessing(app, image, { nodes }, { true }, warm = { _, _ -> },
            providerRequest = { id, input, _, source, target, _, _, _ ->
                calls += id
                if (id == "custom_a") try { awaitCancellation() } finally { cancelled = true }
                OnlineScreenResult(input, emptyList(), emptyList(), source, target)
            }).also(processors::add)
        p.start(); idle(); assertTrue(p.state.value.preparing)
        prefs.edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_b").commit(); idle()
        assertFalse(cancelled); assertEquals(listOf("custom_a"), calls)
        assertEquals("custom_a", p.state.value.onlineProviderId); assertNull(p.result())
        p.close(); idle(); assertTrue(cancelled)
        val next = ScreenProcessing(app, image, { nodes }, { true }, warm = { _, _ -> },
            providerRequest = { id, input, _, source, target, _, _, _ ->
                calls += id; OnlineScreenResult(input, emptyList(), emptyList(), source, target)
            }).also(processors::add)
        next.start(); idle()
        assertEquals("custom_b", next.state.value.onlineProviderId); assertNotNull(next.result())
        assertEquals(listOf("custom_a", "custom_b"), calls)
    }
    @Test fun assistantLocalOnlyCaptureNeverCallsCustomOnlineChannel() {
        app.getSharedPreferences("circle_custom", 0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_online").commit()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        ProviderPolicy.setCopyTextEnabled(app, "custom_online", true)
        var calls = 0
        val p = ScreenProcessing(app, image, { nodes }, { true }, warm = { _, _ -> }, allowOnline = false,
            providerRequest = { _, _, _, _, _, _, _, _ -> calls++; error("No cloud requests") }).also(processors::add)
        p.start(); p.select(ProcessingMode.ONLINE); idle()
        assertEquals(ProcessingMode.LOCAL, p.state.value.preferred); assertEquals(0, calls)
        assertSame(nodes, p.copyNodes(nodes))
    }
    @Test fun validatedCellularPreparesLumoCopyAndSelectedTextTranslation() {
        val caps=NetworkCapabilities();val network=Shadows.shadowOf(caps)
        network.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        network.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        network.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        var calls=0
        val region=ScreenTranslator.Region(Rect(10,20,100,60),nodes.single().fullText).apply{translated="cellular translation"}
        val p=processor(connected={ProcessingSettings.internetReady(caps)},request={input,_,source,target->
            calls++;OnlineScreenResult(input,emptyList(),listOf(region),source,target)
        })
        p.start();idle()
        assertEquals(1,calls);assertTrue(p.state.value.copyOnline);assertTrue(p.state.value.translationOnline)
        assertSame(nodes,p.copyNodes(emptyList()))
        var answer:String?=null
        val watch=p.observeSelection(nodes.single().fullText,java.util.function.BiConsumer{value,error->answer=value;assertNull(error)})
        idle();assertEquals("cellular translation",answer);watch.close()
    }
    @Test fun validatedCellularHandoffDoesNotCancelOrRepeatAnActiveRequest() {
        val caps=NetworkCapabilities();val network=Shadows.shadowOf(caps)
        network.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        network.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        network.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ProcessingSettings.setPreferred(app,ProcessingMode.ONLINE)
        val finish=CompletableDeferred<Unit>();var calls=0;var cancelled=false
        val p=processor(connected={ProcessingSettings.internetReady(caps)},request={input,_,source,target->
            calls++;try{finish.await();OnlineScreenResult(input,emptyList(),emptyList(),source,target)}
            catch(error:CancellationException){cancelled=true;throw error}
        })
        p.start();idle()
        network.removeTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        network.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        p.refreshNetwork();idle()
        assertTrue(p.state.value.online);assertTrue(p.state.value.preparing);assertFalse(cancelled);assertEquals(1,calls)
        finish.complete(Unit);idle();assertNotNull(p.result());assertFalse(p.state.value.preparing)
    }
    @Test fun validatedVpnWorksButInternetCapabilityIsStillRequired() {
        val caps=NetworkCapabilities();val network=Shadows.shadowOf(caps)
        network.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        network.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        network.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertTrue(ProcessingSettings.internetReady(caps))
        network.removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        assertFalse(ProcessingSettings.internetReady(caps))
    }
    @Test fun onDeviceAssistanceWorksWithoutInternetAndNeverInvokesLumo() {
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        var localCalls = 0; var warmed = 0
        val corrected = nodes.map { it.copy(fullText = "on-device corrected") }
        val p = ScreenProcessing(app, image, { nodes }, { false },
            { _, _, _, _ -> error("Cloud must never be called") }, { _, _ -> warmed++ },
            { _, _, source, target -> localCalls++; OnlineScreenResult(corrected, emptyList(), emptyList(), source, target) }
        ).also(processors::add)
        p.start(); idle()
        assertEquals(1, localCalls); assertEquals(1, warmed)
        assertFalse(p.state.value.online); assertTrue(p.state.value.copyAssisted)
        assertSame(corrected, p.copyNodes(nodes)); assertEquals("Local AI", p.state.value.label)
    }
    @Test fun localAiFailureKeepsOcrAndDoesNotFallBackToCloudOrLoop() {
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        var calls = 0
        val p = ScreenProcessing(app, image, { nodes }, { true },
            { _, _, _, _ -> error("Cloud must never be called") }, { _, _ -> },
            { _, _, _, _ -> calls++; throw IOException("Model unavailable") }
        ).also(processors::add)
        p.start(); idle(); repeat(3) { p.refreshNetwork(); idle() }
        assertEquals(1, calls); assertSame(nodes, p.copyNodes(nodes))
        assertTrue(p.state.value.detail!!.contains("Using local results"))
    }
    @Test fun switchingProviderCancelsWorkAndKeepsResultsSeparate() {
        var localCancelled = false; var cloudCalls = 0
        val p = ScreenProcessing(app, image, { nodes }, { true },
            { input, _, source, target -> cloudCalls++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) }, { _, _ -> },
            { _, _, _, _ -> try { awaitCancellation() } finally { localCancelled = true } }
        ).also(processors::add)
        p.start(); p.select(ProcessingMode.ONLINE); idle()
        assertNotNull(p.currentResult())
        p.select(ProcessingMode.LOCAL_AI); idle()
        assertNull(p.currentResult()); assertTrue(p.state.value.preparing)
        p.select(ProcessingMode.ONLINE); idle()
        assertTrue(localCancelled); assertEquals(1, cloudCalls); assertNotNull(p.currentResult())
    }
    @Test fun disablingOnDeviceFeaturesDoesNotEnableLumoOrStopLocalPreparation() {
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        ProcessingSettings.setAiCopyEnabled(app, false); ProcessingSettings.setAiTranslationEnabled(app, false)
        var warmed = 0
        val p = ScreenProcessing(app, image, { nodes }, { true },
            { _, _, _, _ -> error("Cloud disabled") }, { _, _ -> warmed++ },
            { _, _, _, _ -> error("On-device assistance disabled") }
        ).also(processors::add)
        p.start(); idle()
        assertEquals(1, warmed); assertSame(nodes, p.copyNodes(nodes)); assertFalse(p.state.value.preparing)
    }
    @Test fun selectedTextUsesOnDeviceBackendOffline() {
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        val p = ScreenProcessing(app, image, { emptyList() }, { false },
            { _, _, _, _ -> error("Cloud disabled") }, { _, _ -> },
            { _, _, _, _ -> error("No screen text") }, { "testing the beard" }
        ).also(processors::add)
        p.start(); idle()
        var translated: String? = null
        val watch = p.observeSelection("sakalı test etmek", java.util.function.BiConsumer { value, error ->
            translated = value; assertNull(error)
        })
        idle(); assertEquals("testing the beard", translated); watch.close()
    }
    @Test fun slowOnDeviceScreenStopsAtDeadlineAndKeepsOriginalResults() {
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        var cancelled = false; var calls = 0
        val p = ScreenProcessing(app, image, { nodes }, { false },
            { _, _, _, _ -> error("Cloud disabled") }, { _, _ -> },
            { _, _, _, _ -> calls++; try { awaitCancellation() } finally { cancelled = true } }
        ).also(processors::add)
        p.start(); idle()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(120_001, java.util.concurrent.TimeUnit.MILLISECONDS)
        idle()
        assertTrue(cancelled); assertFalse(p.state.value.preparing)
        assertTrue(p.state.value.failure!!.contains("too long")); assertSame(nodes, p.copyNodes(nodes))
        p.refreshNetwork(); idle(); assertEquals(1, calls)
    }
    @Test fun assistantLocalOnlySessionIgnoresCloudPreferencesAndExplicitCloudSelection() {
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        var networkReads = 0; var warmed = 0; var onlineCalls = 0; var localCalls = 0
        val p = ScreenProcessing(app, image, { nodes }, { networkReads++; true },
            { _, _, _, _ -> onlineCalls++; error("Assistant may not upload implicitly") }, { _, _ -> warmed++ },
            { input, _, source, target -> localCalls++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) },
            allowOnline = false
        ).also(processors::add)
        p.start(); idle()
        assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        p.select(ProcessingMode.ONLINE); p.retry(); p.languages("auto", "de"); p.refreshNetwork(); idle()
        assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI); idle()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE); idle()
        assertFalse(p.state.value.online)
        var callbacks = 0
        val watch = p.observeSelection("sakalı test etmek", java.util.function.BiConsumer { answer, failure ->
            callbacks++; assertNull(answer); assertNull(failure)
        })
        idle(); watch.close()
        assertEquals(1, callbacks); assertEquals(0, onlineCalls); assertEquals(0, networkReads); assertEquals(1, warmed)
        p.select(ProcessingMode.LOCAL_AI); idle()
        assertEquals(1, localCalls); assertEquals(0, onlineCalls)
    }
    @Test fun translationStartsLocalEvenWhenCopyDefaultIsLumo() {
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        val p = processor(); p.start(); idle()
        p.activateFeature(true); idle()
        assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        p.activateFeature(false); idle()
        assertEquals(ProcessingMode.ONLINE, p.state.value.preferred)
    }
    @Test fun explicitToolChoiceOverridesOnlyThisFeatureAndResetsOnNextCapture() {
        ProcessingSettings.setAiCopyEnabled(app, false); ProcessingSettings.setAiTranslationEnabled(app, false)
        var calls = 0
        val p = ScreenProcessing(app, image, { nodes }, { false }, warm = { _, _ -> },
            localAiRequest = { input, _, source, target -> calls++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) }).also(processors::add)
        p.start(); p.selectForFeature(ProcessingMode.LOCAL_AI, false); idle()
        assertEquals(1, calls); assertTrue(p.state.value.copyAssisted); assertFalse(p.state.value.translationAssisted)
        assertFalse(ProcessingSettings.aiCopyEnabled(app)); assertEquals(ProcessingMode.LOCAL, ProcessingSettings.preferred(app))
        p.activateFeature(true); idle(); assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        p.activateFeature(false); idle(); assertEquals(ProcessingMode.LOCAL_AI, p.state.value.preferred)
        p.close()
        val next = processor(); next.start(); idle()
        assertEquals(ProcessingMode.LOCAL, next.state.value.preferred); assertFalse(next.state.value.aiCopyEnabled)
    }
    @Test fun translationSessionChoiceDoesNotChangeSavedTranslationDefault() {
        val p = processor(); p.start(); p.activateFeature(true); p.selectForFeature(ProcessingMode.ONLINE, true); idle()
        assertEquals("Lumo", p.state.value.title(ProcessingMode.ONLINE))
        assertEquals(ProcessingMode.LOCAL, ProcessingSettings.translationPreferred(app))
        p.activateFeature(false); idle(); assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        p.activateFeature(true); idle(); assertEquals(ProcessingMode.ONLINE, p.state.value.preferred)
    }
    @Test fun localOnlyAssistantCannotOptInToCloudThroughToolSelector() {
        val p = ScreenProcessing(app, image, { nodes }, { error("No network") }, warm = { _, _ -> }, allowOnline = false).also(processors::add)
        p.start(); p.selectForFeature(ProcessingMode.ONLINE, true); idle()
        assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        assertEquals(listOf(ProcessingMode.LOCAL, ProcessingMode.LOCAL_AI), ScreenProcessingChooser.modes(false))
    }
    @Test fun manualStopCancelsBeforeOcrFinishesAndDoesNotRestartOnConnectivityEvents() {
        val read = CompletableDeferred<List<TextNode>>()
        var modelCalls = 0
        val p = ScreenProcessing(app, image, { read.await() }, { true }, warm = { _, _ -> },
            localAiRequest = { input, _, source, target -> modelCalls++; OnlineScreenResult(input, emptyList(), emptyList(), source, target) }).also(processors::add)
        p.start(); p.selectForFeature(ProcessingMode.LOCAL_AI, false); idle()
        assertTrue(p.state.value.preparing)
        LocalVisionRuntime.stop(app); idle()
        read.complete(nodes); repeat(3) { p.refreshNetwork(); idle() }
        assertEquals(0, modelCalls); assertFalse(p.state.value.preparing)
        assertTrue(p.state.value.failure!!.contains("stopped"))
        p.selectForFeature(ProcessingMode.LOCAL_AI, false); idle()
        assertEquals(1, modelCalls)
    }
    @Test fun copyAssistantDoesNotEnableAiTranslationWhenTranslationDefaultIsLocal() {
        app.getSharedPreferences("circle_custom", 0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY, "custom_copy").commit()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        ProviderPolicy.setCopyTextEnabled(app, "custom_copy", true)
        ProviderPolicy.setTranslateEnabled(app, "custom_copy", true)
        var calls = 0
        val p = ScreenProcessing(app, image, { nodes }, { true }, warm = { _, _ -> },
            providerRequest = { _, input, _, source, target, copy, translate, _ ->
                assertTrue(copy); assertFalse(translate); calls++
                OnlineScreenResult(input, emptyList(), emptyList(), source, target)
            }).also(processors::add)
        p.start(); idle(); assertEquals(1, calls)
        p.activateFeature(true); idle(); assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
    }

    @Test fun braveTextModeDoesNotClaimImageAnalysisAndStillRequiresItsOwnEnabledFeaturesAndConsent() {
        val off=ProcessingState(preferred=ProcessingMode.BRAVE,connected=true,privateAttachments=true)
        assertFalse(off.copyAssisted); assertFalse(off.translationAssisted)
        assertEquals("ask_brave",off.providerId()); assertEquals("Brave AI",off.title(ProcessingMode.BRAVE))
        assertTrue(off.privacy.contains("OCR text only")); assertTrue(off.privacy.contains("stays on this device"))
        val enabled=off.copy(braveCopyEnabled=true,braveTranslationEnabled=true)
        assertTrue(enabled.copyAssisted); assertTrue(enabled.translationAssisted)
        val localOnly=enabled.copy(localOnly=true)
        assertFalse(localOnly.copyAssisted); assertFalse(localOnly.translationAssisted)
        val copyApproved=localOnly.copy(copyOnlineAuthorized=true)
        assertTrue(copyApproved.copyAssisted); assertFalse(copyApproved.translationAssisted)
        assertFalse(copyApproved.copy(connected=false).copyAssisted)
    }


    @Test fun selectedTextPanelUsesTranslationPreferenceAndRestoresCachedCopyMode() {
        ProcessingSettings.setPreferred(app, ProcessingMode.LOCAL_AI)
        var screens = 0
        var texts = 0
        val p = ScreenProcessing(app, image, { nodes }, { false }, warm = { _, _ -> },
            localAiRequest = { input, _, source, target ->
                screens++; OnlineScreenResult(input, emptyList(), emptyList(), source, target)
            },
            localAiSelection = { texts++; "translated" }).also(processors::add)
        p.start(); idle()
        val cached = p.result()
        assertNotNull(cached)
        val watch = p.observePanelSelection("Merhaba") { _, error -> assertNull(error) }
        idle()
        assertEquals(ProcessingMode.LOCAL, p.state.value.preferred)
        assertEquals(0, texts)
        p.selectForFeature(ProcessingMode.LOCAL_AI, true); idle()
        assertEquals(1, texts)
        watch.close(); idle()
        assertEquals(ProcessingMode.LOCAL_AI, p.state.value.preferred)
        assertSame(cached, p.result())
        assertEquals(1, screens)
    }
}
