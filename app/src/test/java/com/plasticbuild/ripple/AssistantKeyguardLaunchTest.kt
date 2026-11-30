package com.plasticbuild.ripple
import com.plasticbuild.ripple.RippleVoiceService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class AssistantKeyguardLaunchTest {
 @Test fun keyguardStartsFreshAssistantWithoutCapturedScreen() {
  val old=AssistantLaunchCapture.begin()
  val service=Robolectric.buildService(RippleVoiceService::class.java).get()
  service.onLaunchVoiceAssistFromKeyguard()
  val launched=shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
  assertEquals(AssistantActivity::class.java.name, launched.component!!.className)
  val current=AssistantLaunchCapture.state.value
  assertNotEquals(old,current.requestId); assertTrue(current.received); assertNull(current.screenshot)
  assertEquals(current.requestId,launched.getStringExtra("assistant_request"))
  AssistantLaunchCapture.close(current.requestId)
 }
}
