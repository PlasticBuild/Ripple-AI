package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Actual CTS/Share UI and production preparation paths. No provider inference or HTTP is requested. */
@RunWith(AndroidJUnit4::class)
class SelectedTextSearchInstrumentedTest {
    @get:Rule val compose=createComposeRule()
    @get:Rule val testName=TestName()
    private val base=ApplicationProvider.getApplicationContext<Context>()
    private val prefix="text-search-test-${UUID.randomUUID()}-"
    private val names=mutableSetOf<String>()
    private val directory=File(base.cacheDir,prefix)
    private val app=object:ContextWrapper(base) {
        override fun getApplicationContext():Context=this
        override fun getNoBackupFilesDir():File=directory
        override fun getSharedPreferences(name:String,mode:Int):SharedPreferences {
            synchronized(names){names+=name};return base.getSharedPreferences(prefix+name,mode)
        }
    }
    // Capture conversations have separate owners from the standalone Lumo website.
    private val sessionsField = LumoSupport::class.java.getDeclaredField("sessions").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    private fun latestLumo() = (sessionsField.get(null) as Map<String,LumoConversation>).entries
        .lastOrNull { it.value.provider == ChatProvider.LUMO }
    private val visible=mutableStateOf(true)
    private var root:View?=null
    private var receiver:ActivityScenario<SelectedTextSearchActivity>?=null
    private lateinit var image:Bitmap
    private val selected="sakalÄ± test etmek & ä¸­æ–‡\nselected reference words"
    private val report=JSONObject().put("passed",false).put("providerInferenceRequested",false)
        .put("limitations","Synthetic pixels and isolated preferences; actual CTS/Share UI. No real model or public search provider response is measured.")

    @Before fun prepareTextOnlyCapture() {
        LumoSupport.endSession()
        assertSharedImageHostingAbsent()
        app.getSharedPreferences("circle_custom",0).edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY,true)
            .putBoolean("prepare_other_search_engines",true).putBoolean("local_ai_fusion",false).commit()
        EngineSupport.NAMES.forEach{EngineSupport.setEnabled(app,it,true)}
        app.getSharedPreferences("ui_prefs",0).edit().putString("search_engine_order","Google,TinEye,Lumo,Local AI,Bing").commit()
        image=Bitmap.createBitmap(400,600,Bitmap.Config.ARGB_8888)
        Canvas(image).apply{drawColor(Color.WHITE);drawText("Synthetic context",20f,100f,Paint().apply{color=Color.BLACK;textSize=24f})}
        compose.setContent {
            val resultOwner=requireNotNull(LocalActivityResultRegistryOwner.current)
            CompositionLocalProvider(LocalContext provides app,LocalActivityResultRegistryOwner provides resultOwner) {
                val view=LocalView.current;SideEffect{root=view.rootView}
                MaterialTheme { if(visible.value)RippleCaptureScreen(image,onClose={},searchModeOverride=false) }
            }
        }
        compose.waitForIdle()
    }
    @After fun cleanup() {
        receiver?.close();receiver=null
        compose.runOnIdle{visible.value=false};compose.waitForIdle()
        compose.runOnIdle{LumoSupport.endSession()}

        synchronized(names){names.toList()}.forEach{base.getSharedPreferences(prefix+it,0).edit().clear().commit()}
        directory.deleteRecursively();if(::image.isInitialized)image.recycle()
    }

    @Test fun copiedTextPreparesIdenticalInputsAcrossTabsWithoutPhotosUploadsOrHiddenBrowsers()=record {
        route("Google",selected)
        assertAgentAvailable("TinEye", false)
        listOf("Google").forEach { name ->
            chooseAgent(name)
            compose.onNodeWithText("Send to ${EngineSupport.label(name)}").assertIsDisplayed()
            compose.onNodeWithText(selected).assertIsDisplayed()
            assertNoBrowsers()
        }
        chooseAgent("Lumo")
        compose.waitUntil(10_000) {
            var staged=false;compose.runOnIdle{staged=latestLumo()?.value?.draft==selected};staged
        }
        compose.onNode(hasSetTextAction()).assertTextEquals(selected)
        compose.runOnIdle {
            val chat=requireNotNull(latestLumo()?.value)
            assertTrue(chat.messages.isEmpty());assertTrue(chat.stagedAttachments.isEmpty());assertEquals(0,chat.submitted)
            report.put("lumoDraftExact",chat.draft==selected).put("implicitImageCount",0)
        }
        chooseAgent("Brave AI")
        compose.onNode(hasSetTextAction()).assertTextEquals(selected)
        assertNoBrowsers()
        chooseAgent("Local AI")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Set up Local AI").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("Set up Local AI").assertIsDisplayed()
        compose.onNodeWithText("Model settings").assertIsDisplayed()
        assertNoBrowsers();assertSharedImageHostingAbsent()
        report.put("engines",org.json.JSONArray(listOf("Google","Brave AI","Lumo","Local AI"))).put("fusionOff",true)
    }

    @Test fun newTextSelectionReplacesPreparedQueriesAndImageSelectionKeepsRetiredEnginesAbsent()=record {
        route("Google",selected)
        val next="SECOND selection & cafÃ©"
        route("Google",next)
        compose.onNodeWithText(next).assertIsDisplayed()
        chooseAgent("Google")
        compose.onNodeWithText(next).assertIsDisplayed()
        compose.onNodeWithText(selected).assertDoesNotExist()
        chooseAgent("Lumo")
        compose.waitUntil(10_000){var exact=false;compose.runOnIdle{exact=latestLumo()?.value?.draft==next};exact}
        compose.onNode(hasSetTextAction()).assertTextEquals(next)
        compose.onNodeWithContentDescription("Collapse results").performClick()
        compose.onNodeWithText("Fullscreen").performClick()
        assertAgentAvailable("TinEye", false)
        compose.waitUntil(10_000){var attached=false;compose.runOnIdle{attached=latestLumo()?.value?.stagedAttachments?.sumOf{it.images.size}==1};attached}
        compose.runOnIdle {
            val chat=requireNotNull(latestLumo()?.value)
            assertEquals(1,chat.stagedAttachments.sumOf{it.images.size});assertEquals(0,chat.submitted)
        }
        assertSharedImageHostingAbsent();report.put("replacementSelectionExact",true).put("explicitImageCount",1).put("retiredTinEyeAbsentForPhoto",true)
    }

    @Test fun androidSharedTextShowsExactPreviewAndDestinationsBeforeSubmittingAnything()=record {
        compose.runOnIdle{visible.value=false};compose.waitForIdle()
        receiver=ActivityScenario.launch(Intent(base,SelectedTextSearchActivity::class.java)
            .setAction(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT,selected))
        compose.onNodeWithTag("shared-text-preview").assertTextEquals(selected).assertIsDisplayed()
        compose.onNodeWithTag("shared-text-engine-TinEye").assertDoesNotExist()
        assertSharedImageHostingAbsent()
        assertNull(latestLumo()?.value)
        report.put("sharedPreviewExact",true).put("submittedBeforeChoice",0)
    }

    @Test fun prunedNativeTextOwnersAreRecreatedWhenTheirTabsAreChosen()=record {
        compose.runOnIdle { app.getSharedPreferences("circle_custom",0).edit().putBoolean("chat_history_saving",false).commit() }
        route("Lumo",selected)
        compose.onNode(hasSetTextAction()).assertTextEquals(selected)
        var previous:String?=null
        compose.runOnIdle {
            previous=requireNotNull(latestLumo()).key
            repeat(3){LumoSupport.prepareLocalDraft(app)}
            assertNull(LumoSupport.conversation(requireNotNull(previous)))
        }
        compose.waitForIdle();assertNoBrowsers()
        for(engine in listOf("Lumo","Brave AI")) {
            chooseAgent(engine)
            compose.onNode(hasSetTextAction()).assertTextEquals(selected)
            assertNoBrowsers()
        }
        compose.runOnIdle {
            assertNotEquals(previous,latestLumo()?.key)
            val recreated=requireNotNull(latestLumo()?.value)
            assertEquals(ChatProvider.LUMO,recreated.provider);assertTrue(recreated.manualOnline)
            assertEquals(selected,recreated.draft);assertTrue(recreated.messages.isEmpty())
            assertTrue(recreated.stagedAttachments.isEmpty());assertEquals(0,recreated.submitted)
        }
        assertSharedImageHostingAbsent()
    }

    @Test fun aSavingNativeResultKeepsItsPlaceholderWithoutCreatingAWebsite()=record {
        compose.runOnIdle { SearchBridge.openEngine(app,LumoSupport.PENDING_ARCHIVE_URL,"Lumo") }
        compose.waitForIdle()
        compose.onNodeWithText("Your previous chat is saved. Select the image or text again to start a new chat.").assertIsDisplayed()
        assertNoBrowsers();assertSharedImageHostingAbsent()
    }

    @Test fun switchingAfterFollowupOffersChoiceAndNewChatUsesOriginalPreparedSelection()=record {
        route("Lumo",selected)
        compose.onNode(hasSetTextAction()).assertTextEquals(selected)
        compose.runOnIdle {
            val source=requireNotNull(latestLumo()?.value)
            source.messages+=LumoMessage("user","Synthetic submitted follow-up")
            source.messages+=LumoMessage("assistant","Synthetic answer belonging only to the source")
        }
        chooseAgent("Brave AI")
        compose.onNodeWithText("Switch to Brave AI?").assertIsDisplayed()
        compose.onNodeWithContentDescription("Slide right to continue chat").assertIsDisplayed()
        compose.onNodeWithText("New chat",useUnmergedTree=true).performClick()
        compose.waitUntil(10_000){compose.onAllNodesWithText("Switch to Brave AI?").fetchSemanticsNodes().isEmpty()}
        compose.onNode(hasSetTextAction()).assertTextEquals(selected)
        compose.onNodeWithText("Synthetic submitted follow-up").assertDoesNotExist()
        compose.onNodeWithText("Synthetic answer belonging only to the source").assertDoesNotExist()
        assertNoBrowsers();assertSharedImageHostingAbsent()
        report.put("transferChoiceAfterFollowup",true).put("newAgentOriginalSelection",true)
    }

    private fun route(engine:String,value:String) {
        compose.runOnIdle{SearchSupport.route(app,engine,value)}
        compose.waitUntil(10_000){compose.onAllNodesWithTag("screen-search-agent-selector").fetchSemanticsNodes().isNotEmpty()}
        compose.waitForIdle()
    }
    private fun chooseAgent(engine:String) {
        compose.onAllNodesWithTag("screen-search-agent-selector").onFirst().performClick()
        compose.onNodeWithTag("screen-search-agent-$engine").performClick()
        compose.waitForIdle()
    }
    private fun assertAgentAvailable(engine:String,available:Boolean) {
        compose.onAllNodesWithTag("screen-search-agent-selector").onFirst().performClick()
        if(available)compose.onNodeWithTag("screen-search-agent-$engine").assertIsDisplayed()
        else compose.onNodeWithTag("screen-search-agent-$engine").assertDoesNotExist()
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
    }
    private fun assertNoBrowsers() {
        compose.runOnIdle {
            fun count(view:View):Int=(if(view is WebView)1 else 0)+if(view is ViewGroup)(0 until view.childCount).sumOf{count(view.getChildAt(it))}else 0
            assertEquals(0,count(requireNotNull(root)))
        }
    }
    private fun record(block:()->Unit) {
        val started=android.os.SystemClock.elapsedRealtime()
        report.put("startedAtMillis",System.currentTimeMillis())
            .put("appVersionCode",base.packageManager.getPackageInfo(base.packageName,0).longVersionCode)
        try{block();report.put("passed",true)}catch(failure:Throwable){report.put("failure",failure.toString());throw failure}
        finally {
            val external=requireNotNull(base.getExternalFilesDir(null))
            val name="ripple128-selected-text-${testName.methodName}"
            var screenshotName:String?=null
            runCatching {
                if (InstrumentationRegistry.getArguments().getString("captureTestScreen") == "true") InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let{bitmap->
                    try { File(external,"$name.png").outputStream().use{output->bitmap.compress(Bitmap.CompressFormat.PNG,100,output)};screenshotName="$name.png" }
                    finally { bitmap.recycle() }
                }
            }.onFailure{report.put("screenshotFailure",it.toString())}
            File(external,"$name.json").writeText(report.put("test",testName.methodName).put("elapsedMillis",android.os.SystemClock.elapsedRealtime()-started)
                .put("sharedImageHostingAbsent",true).put("screenshot",screenshotName?:JSONObject.NULL).toString(2))
        }
    }
}
