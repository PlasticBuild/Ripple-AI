package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import java.io.IOException
import java.util.function.BiConsumer
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ScreenOnlineConsentTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val image = Bitmap.createBitmap(400, 240, Bitmap.Config.ARGB_8888)
    private val nodes = listOf(TextNode("0", "sakalı", Rect(10,20,100,60),
        listOf(Word("sakalı",0,0,6,RectF(10f,20f,100f,60f)))))
    private val processors = mutableListOf<ScreenProcessing>()
    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom",0).edit().clear()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY,true).commit()
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
    }
    @After fun finish() { processors.forEach { it.close() }; idle(); image.recycle() }
    private fun processor(connected: () -> Boolean = { true }, read: suspend () -> List<TextNode> = { nodes },
        request: suspend (List<TextNode>, Bitmap, String, String) -> OnlineScreenResult = { input,_,source,target ->
            OnlineScreenResult(input, emptyList(), emptyList(), source, target)
        }, warm: (android.content.Context, Bitmap) -> Unit = { _,_ -> }): ScreenProcessing =
        ScreenProcessing(app,image,read,connected,request,warm).also(processors::add)

    @Test fun savedOnlineModeAndToolAttachmentNeverUploadUntilSend() {
        var calls=0; var warmed=0
        val p=processor(request={ _,_,_,_ -> calls++; error("Automatic upload forbidden") },warm={_,_->warmed++})
        p.start(); p.activateFeature(false); p.refreshNetwork(); idle()
        assertEquals(0,calls); assertEquals(1,warmed)
        assertFalse(p.state.value.preparing); assertFalse(p.state.value.copyAssisted)
        assertTrue(p.state.value.detail.orEmpty().startsWith("Ready to send"))
        assertTrue(p.control(app).isEnabled)
        assertEquals(ProcessingMode.ONLINE,ProcessingSettings.preferred(app))
    }

    @Test fun oneSendOnlyAuthorizesCopyAndDoesNotChangeDefaults() {
        app.getSharedPreferences("circle_custom",0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val requests=mutableListOf<Pair<Boolean,Boolean>>()
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerRequest={ id,input,_,source,target,copy,translate,local ->
                ScreenOnlinePolicy.requireAllowed(app,id,copy,translate)
                assertFalse(local); requests.add(copy to translate)
                OnlineScreenResult(input,emptyList(),emptyList(),source,target)
            }).also(processors::add)
        p.start(); idle(); assertTrue(requests.isEmpty())
        p.selectForFeature(ProcessingMode.ONLINE,false); idle()
        assertEquals(listOf(true to false),requests)
        repeat(3) { p.refreshNetwork(); idle() }
        assertEquals(1,requests.size)
        p.activateFeature(true); idle(); assertEquals(1,requests.size)
        p.selectForFeature(ProcessingMode.ONLINE,true); idle()
        assertEquals(listOf(true to false,false to true),requests)
        assertEquals(ProcessingMode.ONLINE,ProcessingSettings.preferred(app))
        assertFalse(ProviderPolicy.copyTextEnabled(app,"custom_screen"))
    }

    @Test fun unfinishedSendIsCancelledOnHideAndResumeDoesNotResend() {
        var calls=0; var cancelled=false
        val p=processor(request={_,_,_,_-> calls++; try { awaitCancellation() } finally { cancelled=true }})
        p.start(); p.selectForFeature(ProcessingMode.ONLINE,false); idle()
        p.pause(); idle(); assertTrue(cancelled)
        p.resume(); p.refreshNetwork(); idle()
        assertEquals(1,calls); assertFalse(p.state.value.preparing)
        assertTrue(p.state.value.detail.orEmpty().startsWith("Ready to send"))
    }

    @Test fun connectionLossAndOfflineClickDoNotQueueFutureUpload() {
        var connected=true; var calls=0
        val p=processor(connected={connected},request={_,_,_,_-> calls++; awaitCancellation()})
        p.start(); p.selectForFeature(ProcessingMode.ONLINE,false); idle()
        connected=false; p.refreshNetwork(); p.selectForFeature(ProcessingMode.ONLINE,false); idle()
        connected=true; p.refreshNetwork(); idle()
        assertEquals(1,calls); assertFalse(p.state.value.copyAssisted)
        p.selectForFeature(ProcessingMode.ONLINE,false); idle(); assertEquals(2,calls)
    }

    @Test fun changingLanguagesRevokesTheOldCaptureSend() {
        val outputs=mutableListOf<String>()
        val p=processor(request={input,_,source,target->outputs.add(target);OnlineScreenResult(input,emptyList(),emptyList(),source,target)})
        p.start(); p.selectForFeature(ProcessingMode.ONLINE,true); idle()
        p.languages("tr","de"); p.refreshNetwork(); idle()
        assertEquals(listOf("en"),outputs); assertFalse(p.state.value.translationAssisted)
        p.selectForFeature(ProcessingMode.ONLINE,true); idle()
        assertEquals(listOf("en","de"),outputs)
    }

    @Test fun enablingLocalOnlyDuringLocalPreparationCancelsBeforeTransport() {
        ChatRoutingSettings.setLocalOnly(app,false)
        val read=CompletableDeferred<List<TextNode>>(); var uploads=0
        val p=processor(read={read.await()},request={_,_,_,_->uploads++;error("No upload")})
        p.start(); idle(); ChatRoutingSettings.setLocalOnly(app,true); idle()
        read.complete(nodes); idle()
        assertEquals(0,uploads); assertFalse(p.state.value.copyAssisted)
    }

    @Test fun selectedTextSendDoesNotUploadScreenOrAuthorizeNextSelection() {
        app.getSharedPreferences("circle_custom",0).edit().putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        var screenshots=0; val sent=mutableListOf<String>(); val answers=mutableListOf<String>()
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerRequest={_,_,_,_,_,_,_,_->screenshots++;error("A text grant cannot upload a screenshot")},
            providerSelection={id,text,local->
                assertFalse(local); ScreenOnlinePolicy.requireAllowed(app,id,translate=true,selection=text)
                sent.add(text);"translated: $text"
            }).also(processors::add)
        p.start(); p.activateFeature(true)
        val first=p.observeSelection("Merhaba",BiConsumer { answer,error-> assertNull(error);if(answer!=null) answers.add(answer) })
        idle(); assertTrue(sent.isEmpty())
        p.selectForFeature(ProcessingMode.ONLINE,true); idle()
        assertEquals(listOf("Merhaba"),sent); assertEquals(listOf("translated: Merhaba"),answers)
        first.close()
        val second=p.observeSelection("dünya",BiConsumer { _,error->assertNull(error) })
        idle(); assertEquals(1,sent.size);assertEquals(0,screenshots)
        p.selectForFeature(ProcessingMode.ONLINE,true); idle()
        assertEquals(listOf("Merhaba","dünya"),sent);assertEquals(0,screenshots)
        second.close()
    }

    @Test fun directProviderFeatureOptInCannotBypassLocalOnly() = runBlocking {
        val error=runCatching { ProviderScreenProcessor.process(app,"not_loaded",nodes,image,"auto","en",true,false,false,sessionOptIn=true) }.exceptionOrNull()
        assertTrue(error is IOException); assertTrue(error!!.message.orEmpty().contains("Local only"))
        assertTrue(runCatching { ProviderScreenProcessor.selection(app,"not_loaded","Merhaba",false,sessionOptIn=true) }.exceptionOrNull() is IOException)
    }

    @Test fun grantIsBoundToProviderFeatureAndExactTextWithoutChangingGlobalPolicy() = runBlocking {
        ScreenOnlinePolicy.run(app,"primary",copy=false,translate=true,selection="secret",explicit=true) {
            ScreenOnlinePolicy.requireAllowed(app,"primary",translate=true,selection="secret")
            for (request in listOf<suspend () -> Unit>(
                { ScreenOnlinePolicy.requireAllowed(app,"other",translate=true,selection="secret") },
                { ScreenOnlinePolicy.requireAllowed(app,"primary",copy=true,selection="secret") },
                { ScreenOnlinePolicy.requireAllowed(app,"primary",translate=true,selection=null) },
                { ScreenOnlinePolicy.requireAllowed(app,"primary",translate=true,selection="different") }))
                assertTrue(runCatching { request() }.exceptionOrNull() is IOException)
        }
        assertTrue(ChatRoutingSettings.localOnly(app))
        assertTrue(runCatching { ScreenOnlinePolicy.requireAllowed(app,"primary",translate=true,selection="secret") }.exceptionOrNull() is IOException)
    }

    @Test fun consentCannotBeClaimedTwiceOrReusedForDifferentContent() {
        val consent=ScreenOnlineConsent("provider",true,"tr","en","Merhaba")
        assertTrue(consent.matches("provider","tr","en","Merhaba"))
        assertFalse(consent.matches("provider","tr","de","Merhaba"))
        assertFalse(consent.matches("provider","tr","en",null))
        assertTrue(consent.claim());assertFalse(consent.claim())
    }

    @Test fun searchChooserKeepsExplicitDestinationLabelsAndStagesLumo() {
        assertEquals("Send to Google AI",SearchSupport.destinationLabel(app,"Google"))
        assertEquals("Prepare for Lumo",SearchSupport.destinationLabel(app,"Lumo"))
        assertEquals("Local AI",SearchSupport.destinationLabel(app,"Local AI"))
    }

    @Test fun braveSelectionAuthorizesOnlyCurrentTextFeatureAndHideRetiresItsRequest() {
        ProcessingSettings.setPreferred(app,ProcessingMode.BRAVE)
        val original=app.getSharedPreferences("circle_custom",0).all.toMap()
        var calls=0; var cancelled=false
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerRequest={id,_,_,_,_,copy,translate,local->
                assertEquals("ask_brave",id); assertTrue(copy); assertFalse(translate); assertFalse(local)
                ScreenOnlinePolicy.requireAllowed(app,id,copy,translate)
                calls++; try { awaitCancellation() } finally { cancelled=true }
            }).also(processors::add)
        p.start();idle();assertEquals(0,calls)
        p.selectForFeature(ProcessingMode.BRAVE,false);idle();assertEquals(1,calls)
        assertTrue(p.state.value.copyOnlineAuthorized);assertFalse(p.state.value.translationOnlineAuthorized)
        p.pause();idle();assertTrue(cancelled)
        p.resume();p.refreshNetwork();idle();assertEquals(1,calls)
        assertEquals(original,app.getSharedPreferences("circle_custom",0).all)
    }


    @Test fun translationPanelWithoutLocalOnlySendsOnlySelectedTextAndRestoresCopy() {
        ChatRoutingSettings.setLocalOnly(app,false)
        ProcessingSettings.setPreferred(app,ProcessingMode.LOCAL)
        app.getSharedPreferences("circle_custom",0).edit()
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        val sent=mutableListOf<String>()
        var screenshots=0
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerRequest={_,_,_,_,_,_,_,_->screenshots++;error("Never upload the whole screen from a text panel")},
            providerSelection={_,text,_->sent.add(text);"translated"}).also(processors::add)
        p.start();idle()
        val watch=p.observePanelSelection("Merhaba",BiConsumer { _,error->assertNull(error) })
        p.activateFeature(true);p.selectForFeature(ProcessingMode.ONLINE,true);idle()
        assertEquals(listOf("Merhaba"),sent)
        assertTrue(p.state.value.privacy.contains("selected text"))
        assertFalse(p.state.value.preparing)
        assertNull(p.state.value.mediaConsentToken)
        p.refreshNetwork();idle()
        watch.close();idle()
        assertEquals(ProcessingMode.LOCAL,p.state.value.preferred)
        assertFalse(p.state.value.translationEnabled)
        assertFalse(p.state.value.selectedTextActive)
        p.activateFeature(true);p.refreshNetwork();idle()
        assertEquals(ProcessingMode.LOCAL,p.state.value.preferred)
        assertEquals(0,screenshots)
    }

    @Test fun panelClearsPreviousAnswerDuringProviderSwitchAndIgnoresOldOwnerClose() {
        ChatRoutingSettings.setLocalOnly(app,false)
        ProcessingSettings.setPreferred(app,ProcessingMode.LOCAL)
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.LOCAL_AI)
        app.getSharedPreferences("circle_custom",0).edit()
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        ProviderPolicy.setTranslateEnabled(app,"custom_screen",true)
        val next=CompletableDeferred<String>()
        var calls=0
        var latest:String?=null
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            localAiRequest={_,_,_,_->error("No full-screen AI request")},
            localAiSelection={"first"},
            providerRequest={_,_,_,_,_,_,_,_->error("No image request")},
            providerSelection={_,_,_->calls++;next.await()}).also(processors::add)
        p.start();idle()
        val callback=BiConsumer<String?,String?> { value,error->assertNull(error);latest=value }
        val old=p.observePanelSelection("Hola",callback);idle()
        assertEquals("first",latest)
        p.selectForFeature(ProcessingMode.ONLINE,true);idle()
        assertNull(latest);assertEquals(1,calls)
        val replacement=p.observePanelSelection("Buenos días",callback);old.close();idle()
        assertTrue(p.state.value.selectedTextActive)
        assertEquals(ProcessingMode.ONLINE,p.state.value.preferred)
        assertEquals(2,calls)
        next.complete("second");idle()
        assertEquals("second",latest)
        replacement.close();idle()
        assertEquals(ProcessingMode.LOCAL,p.state.value.preferred)
        assertFalse(p.state.value.selectedTextActive)
    }

    @Test fun lateProviderAnswerDoesNotTurnAHighlightedWordIntoAWholePassage() {
        app.getSharedPreferences("circle_custom",0).edit()
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val delayed=CompletableDeferred<String>()
        val sent=mutableListOf<String>()
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerSelection={_,text,_->sent.add(text);delayed.await()}).also(processors::add)
        p.start();idle()
        val panel=TextTranslation.Panel(app,"Merhaba")
        panel.localAnswer="Local answer only"
        panel.startOnline();idle()
        p.selectForFeature(ProcessingMode.ONLINE,true);idle()
        assertEquals(listOf("Merhaba"),sent)
        android.text.Selection.setSelection(panel.result.text as android.text.Spannable,12,6)
        assertEquals("answer",panel.searchText())
        delayed.complete("The complete provider result")
        idle()
        repeat(3){panel.render()}
        assertTrue(panel.holdingLocal)
        assertEquals("answer",panel.searchText())
        panel.copyButton.performClick()
        assertEquals("answer",app.getSystemService(android.content.ClipboardManager::class.java)
            .primaryClip!!.getItemAt(0).text.toString())
        panel.compareButton.performClick()
        assertEquals("The complete provider result",panel.searchText())
        panel.compareButton.performClick()
        assertEquals("Merhaba",panel.searchText())
        assertEquals(1,sent.size)
        panel.onlineWatch.close()
        idle()
    }

    @Test fun selectedTextPanelRetryExplicitlyResendsOnlyTheFailedTextOnce() {
        app.getSharedPreferences("circle_custom",0).edit()
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val sent=mutableListOf<String>()
        var screenshots=0
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerRequest={_,_,_,_,_,_,_,_->screenshots++;error("Unexpected screenshot")},
            providerSelection={id,text,local->
                assertFalse(local)
                ScreenOnlinePolicy.requireAllowed(app,id,translate=true,selection=text)
                sent.add(text)
                if(sent.size==1) throw IOException("Temporary failure")
                "Hello"
            }).also(processors::add)
        p.start();idle()
        val panel=TextTranslation.Panel(app,"Merhaba")
        panel.localAnswer="Offline answer"
        panel.startOnline();idle()
        assertTrue(sent.isEmpty())
        p.selectForFeature(ProcessingMode.ONLINE,true);idle()
        assertEquals(listOf("Merhaba"),sent)
        assertEquals("Offline answer",panel.translated)
        assertEquals("Resend",panel.retryButton.text.toString())
        assertEquals(android.view.View.VISIBLE,panel.retryButton.visibility)
        assertTrue(panel.retryButton.performClick());idle()
        assertEquals(listOf("Merhaba","Merhaba"),sent)
        assertEquals("Hello",panel.translated)
        assertEquals(android.view.View.GONE,panel.retryButton.visibility)
        p.pause();p.resume();p.refreshNetwork();idle()
        panel.onlineWatch.close();idle()
        assertEquals(2,sent.size)
        assertEquals(0,screenshots)
        assertTrue(ChatRoutingSettings.localOnly(app))
    }

    @Test fun obsoletePanelRetryCannotAuthorizeAnotherSelection() {
        app.getSharedPreferences("circle_custom",0).edit()
            .putString(ProcessingSettings.ONLINE_PROVIDER_KEY,"custom_screen").commit()
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.ONLINE)
        val sent=mutableListOf<String>()
        val p=ScreenProcessing(app,image,{nodes},{true},warm={_,_->},
            providerSelection={_,text,_->sent.add(text);throw IOException("Offline")}).also(processors::add)
        p.start();idle()
        val panel=TextTranslation.Panel(app,"Old selection")
        panel.localAnswer="Offline answer"
        panel.startOnline();p.selectForFeature(ProcessingMode.ONLINE,true);idle()
        assertEquals(listOf("Old selection"),sent)
        assertEquals("Offline answer",panel.searchText())
        val replacement=p.observePanelSelection("New selection"){_,_->}
        idle()
        assertNull("stale panel can no longer copy or search the old answer", panel.searchText())
        panel.retryButton.performClick();idle()
        assertEquals(listOf("Old selection"),sent)
        assertFalse(p.state.value.translationOnlineAuthorized)
        panel.onlineWatch.close()
        p.selectForFeature(ProcessingMode.ONLINE,true);idle()
        assertEquals(listOf("Old selection","New selection"),sent)
        replacement.close();idle()
    }
}
