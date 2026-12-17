package com.plasticbuild.ripple

import android.graphics.*
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import android.view.MotionEvent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import kotlinx.coroutines.runBlocking
import org.junit.*

class CaptureFollowupTest {
    @Test fun findThroughHeader() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val image = runner.context.assets.open("ripple-copy-layout.png").use { BitmapFactory.decodeStream(it) }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var manager: CopyTextOverlayManager
            scenario.onActivity { a ->
                manager = CopyTextOverlayManager(a,image,true)
                a.setContentView(manager.getOverlayView {})
            }
            Assert.assertTrue(runBlocking { manager.recognizedText() }.isNotEmpty())
            runner.waitForIdleSync()
            val hint = "Select text or circle an area to copy."
            onView(withText(hint)).check(matches(isDisplayed()))
            try {
                scenario.onActivity { a ->
                    val root = a.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                    val dp = a.resources.displayMetrics.density
                    val t = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(t,t,action,root.width-56*dp,ThemeSupport.controlTop(a)+24*dp,0)
                        try { Assert.assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                }
                onView(withHint("Find on this screen")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).check(matches(isDisplayed()))
            scenario.onActivity { a ->
                    val root = a.findViewById<android.view.ViewGroup>(android.R.id.content)
                    val hints = arrayListOf<android.view.View>()
                    root.findViewsWithText(hints,hint,android.view.View.FIND_VIEWS_WITH_TEXT)
                    Assert.assertTrue(hints.none { it.isShown })
                }
            } finally { scenario.onActivity { manager.release() } }
        }
        image.recycle()
    }

    @Test fun syntheticVision() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("liveShapes")=="yes")
        val image = Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.drawColor(Color.WHITE)
        c.drawCircle(256f,135f,112f,Paint().apply {color=Color.RED})
        c.drawRect(171f,298f,341f,468f,Paint().apply {color=Color.BLUE})
        runBlocking {
            val attachment = LumoAttachments.fromBitmap(image,"Screen selection")
            val history = listOf(LumoMessage(role="user",text="What objects are visible? Give their colors and positions.",attachments=listOf(attachment)))
            val described = args.getString("descriptionFixture")=="yes"
            val input = if (!described) history else listOf(LumoMessage("user", "On-device description of selected area (reference only): a red circle above a blue square on white."),LumoMessage("assistant","I could not see the image."),LumoMessage("user","Use the on-device description of my original selection to describe the objects and their colors."))
            val wire = LumoProtocol.encryptedPayload(input,model=LumoModel.MAX.id,allowWebSearch=false)
            Assert.assertEquals(!described, wire.payload.toString().contains("image_url"))
            val reply = LumoTransport.request(wire.payload,wire.crypto)
            if (!described && args.getString("liveFollowup")=="yes") {
                val next = history + LumoMessage("assistant", reply) + LumoMessage("user","What color is the shape below the circle? Reply with only its color.")
                val followup = LumoProtocol.encryptedPayload(next,model=LumoModel.MAX.id,allowWebSearch=false)
                val answer = LumoTransport.request(followup.payload,followup.crypto)
                Assert.assertTrue(answer.take(120),answer.contains("blue",true) && !answer.contains("red",true))
            }
            Assert.assertTrue(reply.take(250),listOf("red","blue","square","circle").all { reply.contains(it,true) })
        }
        image.recycle()
    }
}



class CropRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun sendOnlyLocalDescription() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveRecovery")=="yes")
        val app = compose.activity.applicationContext
        val image = Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.drawColor(Color.WHITE)
        c.drawCircle(256f,135f,112f,Paint().apply {color=Color.RED})
        c.drawRect(171f,298f,341f,468f,Paint().apply {color=Color.BLUE})
        val attachment = runBlocking { LumoAttachments.fromBitmap(image) }
        lateinit var chat:LumoConversation
        lateinit var url:String
        val previous = ChatRoutingSettings.localOnly(app)
        val fusion = LocalFusion.enabled(app)
        try {
            compose.runOnIdle {
                LocalFusion.setEnabled(app,true)
                ChatRoutingSettings.setLocalOnly(app,true)
                url = requireNotNull(LumoSupport.prepareCaptureNative(app,ChatProvider.LUMO,bitmap=image))
                chat = requireNotNull(LumoSupport.conversation(url))
                val seed = LumoMessage("user","Describe the colors and shapes.",listOf(attachment))
                chat.messages.add(seed)
                chat.retainScreenSeed(seed.id)
                chat.messages.add(LumoMessage("assistant","I could not see the image."))
                chat.start()
                ChatRoutingSettings.setLocalOnly(app,false)
                compose.activity.setContent { LumoChat(url) }
            }
            compose.onNodeWithText("Send local description to Lumo").performScrollTo().performClick()
            compose.waitUntil(120000) { !chat.busy && (chat.messages.size >= 3 || chat.error!=null) }
            compose.runOnIdle {
                Assert.assertNull(chat.error)
                Assert.assertEquals(4,chat.messages.size)
                val reply=chat.messages.last().text
                Assert.assertTrue(reply.take(350),listOf("red","blue","circle","square").all { reply.contains(it,true) })
            }
        } finally {
            compose.runOnIdle {
                LocalFusion.setEnabled(app,fusion)
                ChatRoutingSettings.setLocalOnly(app,previous)
                if (runCatching { url }.isSuccess) LumoSupport.closeSearchConversation(url)
            }
        }
    }
}



