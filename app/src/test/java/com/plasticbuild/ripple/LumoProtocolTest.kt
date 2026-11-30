package com.plasticbuild.ripple
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class LumoProtocolTest {
 @Test fun mainChatUsesNeutralAssistantPromptWithoutScreenSearchInstructions(){
  val payload=LumoProtocol.payload(listOf(LumoMessage("user","Help me plan dinner")),
   systemPrompt=LumoConversation.HOME_SYSTEM_PROMPT,visualSearchPrompt=false)
  val system=payload.getJSONArray("messages").getJSONObject(0).getString("content")
  assertEquals(LumoConversation.HOME_SYSTEM_PROMPT,system)
  assertFalse(system.contains(LumoPromptSettings.PHOTO_FOCUS))
  assertFalse(system.contains("Circle to Search",ignoreCase=true))
 }
 @Test fun continuedMainChatIncludesItsPriorRoleHistoryAndPhotos(){
  val history=mutableListOf(LumoMessage("user","What is this?",listOf(LumoAttachment("Photo",listOf(LumoImage(PhotoPrivacyFixtures.JPEG))))))
  repeat(50){history.add(LumoMessage(if(it%2==0)"assistant" else "user","Turn $it"))}
  val context=LumoProtocol.context(history,79)
  assertEquals(history,context)
  val wire=LumoProtocol.payload(context,systemPrompt=LumoConversation.HOME_SYSTEM_PROMPT,visualSearchPrompt=false).getJSONArray("messages")
  assertEquals(52,wire.length())
  assertEquals("assistant",wire.getJSONObject(2).getString("role"))
  assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",wire.getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url"))
 }
 @Test fun followUpImagesAndDocumentsStayOnTheirOwnTurns(){
  val first=LumoMessage("user","Hidden instructions",listOf(LumoAttachment("First crop",listOf(LumoImage(PhotoPrivacyFixtures.JPEG)))),null)
  val second=LumoMessage("user","Use this attachment",listOf(LumoAttachment("Next crop",listOf(LumoImage(PhotoPrivacyFixtures.JPEG))),LumoAttachment("notes.txt",text="ORCHID-17")),null)
  val history=listOf(first,LumoMessage("assistant","A red square"),second)
  val payload=LumoProtocol.payload(history).getJSONArray("messages")
  assertNull(first.displayText);assertEquals("Hidden instructions",payload.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text"))
  assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",payload.getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url"))
  val next=payload.getJSONObject(3).getJSONArray("content")
  assertTrue(next.getJSONObject(0).getString("text").contains("ORCHID-17"))
  assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",next.getJSONObject(1).getJSONObject("image_url").getString("url"))
 }
 @Test fun reducingWireContextKeepsVisibleHistoryAndOriginalPhoto(){
  val history=mutableListOf(LumoMessage("user","Initial",listOf(LumoAttachment("First",listOf(LumoImage("first")))),null))
  repeat(30){history.add(LumoMessage(if(it%2==0)"assistant" else "user","turn $it"))}
  val context=LumoProtocol.context(history)
  assertEquals(31,history.size);assertTrue(context.size<=20)
  assertEquals(history.first().id,context.first().id);assertEquals(history.last().id,context.last().id)
  assertEquals("first",context.first().attachments.first().images.first().jpeg)
 }
 @Test fun textAttachmentsDoNotPretendToBeImages(){
  val payload=LumoProtocol.payload(listOf(LumoMessage("user","Explain",listOf(LumoAttachment("notes.txt",text="Turkish: sakalı test etmek")))))
  val body=payload.getJSONArray("messages").getJSONObject(1).getString("content")
  assertTrue(body.contains("sakalı test etmek"));assertFalse(body.contains("image_url"))
 }
 @Test fun textEncodingAndResidentMemoryAreAccountedFor(){
  assertEquals("Türkçe",LumoAttachments.decodeText("Türkçe".toByteArray(Charsets.UTF_8)))
  assertEquals("中文",LumoAttachments.decodeText("中文".toByteArray(Charsets.UTF_16)))
  val preview=android.graphics.Bitmap.createBitmap(100,100,android.graphics.Bitmap.Config.ARGB_8888)
  val attachment=LumoAttachment("image",listOf(LumoImage("abc",preview)))
  assertTrue(attachment.bytes>=40006);attachment.discard();assertTrue(preview.isRecycled)
 }
 @Test(expected=java.io.IOException::class) fun binaryFilesAreNotSentAsText(){LumoAttachments.decodeText(byteArrayOf(0,1,2,3))}
 @Test(expected=java.io.IOException::class) fun excessiveTextIsRejectedWithoutSilentTruncation(){LumoAttachments.decodeText("a".repeat(64001).toByteArray())}
 @Test fun actualImageAndContentPromptAreSentTogether(){
  val payload=LumoProtocol.payload(listOf(LumoMessage("user","Identify this")),PhotoPrivacyFixtures.JPEG)
  val messages=payload.getJSONArray("messages")
  assertTrue(messages.getJSONObject(0).getString("content").contains(LumoPromptSettings.PHOTO_FOCUS))
  val content=messages.getJSONObject(1).getJSONArray("content")
  assertEquals("Identify this",content.getJSONObject(0).getString("text"))
  assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",content.getJSONObject(1).getJSONObject("image_url").getString("url"))
  assertTrue(payload.getBoolean("stream"));assertEquals("web_search",payload.getJSONArray("tools").getJSONObject(0).getString("name"))
 }
 @Test fun textDoesNotInventAnAttachment(){
  val payload=LumoProtocol.payload(listOf(LumoMessage("user","sakalı test etmek")),null)
  assertEquals("sakalı test etmek",payload.getJSONArray("messages").getJSONObject(1).getString("content"))
 }
 @Test fun streamChunksAndUsageAreHandled(){
  assertEquals("hello",LumoProtocol.token("""{"choices":[{"delta":{"content":"hello"}}]}"""))
  assertNull(LumoProtocol.token("""{"choices":[],"usage":{"total_tokens":5}}"""))
  assertNull(LumoProtocol.token("""{"choices":[{"delta":{"content":null},"finish_reason":"stop"}]}"""))
 }
 @Test(expected=java.io.IOException::class) fun errorsAreNotPresentedAsAnswers(){ LumoProtocol.token("""{"error":{"message":"rate limited"}}""") }
}
