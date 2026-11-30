package com.plasticbuild.ripple
import android.widget.Switch
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class BrowserLinkModeTest {
 @Before fun resetMode() { RuntimeEnvironment.getApplication().getSharedPreferences("circle_custom",0).edit().remove("default_browser_links").commit() }
 private class Target:SearchBridge.Target {
  var url:String?=null
  override fun open(url:String,engine:String) {}
  override fun openResult(url:String):Boolean {this.url=url;return true}
 }
 @Test fun defaultModeKeepsExactLinkEmbeddedAndExplicitBrowserModeStaysExternal() {
  val app=RuntimeEnvironment.getApplication();val target=Target();SearchBridge.register(target)
  try {
   assertFalse(BrowserLinks.useDefault(app));val url="https://example.org/page?q=one%20two#section"
   assertFalse(app.getSharedPreferences("circle_custom",0).contains("default_browser_links"))
   SearchSupport.resultBrowser(app,url);assertEquals(url,target.url);assertNull(shadowOf(app).nextStartedActivity)
   BrowserLinks.setUseDefault(app,true);SearchSupport.resultBrowser(app,url);assertEquals(url,shadowOf(app).nextStartedActivity.dataString)
  }finally {SearchBridge.unregister(target);BrowserLinks.setUseDefault(app,true)}
 }
 @Test fun explicitBrowserButtonStaysExternalInEmbeddedMode() {
  val app=RuntimeEnvironment.getApplication();val target=Target();SearchBridge.register(target);BrowserLinks.setUseDefault(app,false)
  try {SearchSupport.browser(app,"https://example.org/photo");assertEquals("https://example.org/photo",shadowOf(app).nextStartedActivity.dataString);assertNull(target.url)}
  finally {SearchBridge.unregister(target);BrowserLinks.setUseDefault(app,true)}
 }
 @Test fun disposedOverlayFallsBackToBrowserAndStaleDisposeKeepsCurrentTarget() {
  val app=RuntimeEnvironment.getApplication();val old=Target();val current=Target();BrowserLinks.setUseDefault(app,false)
  SearchBridge.register(old);SearchBridge.register(current);SearchBridge.unregister(old)
  try {SearchSupport.resultBrowser(app,"https://example.org/current");assertEquals("https://example.org/current",current.url);assertNull(old.url);assertNull(shadowOf(app).nextStartedActivity)}
  finally {SearchBridge.unregister(current)}
  try {SearchSupport.resultBrowser(app,"https://example.org/fallback");assertEquals("https://example.org/fallback",shadowOf(app).nextStartedActivity.dataString)}
  finally {BrowserLinks.setUseDefault(app,true)}
 }
 @Test fun unsupportedSchemesAreNotGivenToEmbeddedPage() {
  val app=RuntimeEnvironment.getApplication();val target=Target();SearchBridge.register(target);BrowserLinks.setUseDefault(app,false)
  try {SearchSupport.resultBrowser(app,"javascript:alert(1)");SearchSupport.resultBrowser(app,"file:///sdcard/private");assertNull(target.url);assertNull(shadowOf(app).nextStartedActivity)}
  finally {SearchBridge.unregister(target);BrowserLinks.setUseDefault(app,true)}
 }
 @Test fun settingsToggleSavesModeAndRemainsGatedByAccessibility() {
  val app=RuntimeEnvironment.getApplication();val menu=SettingsAccess(app,true);menu.bind(true,true,{},{});
  val toggle=(0 until menu.childCount).map{menu.getChildAt(it)}.filterIsInstance<Switch>().single()
  try {assertFalse(toggle.isChecked);toggle.isChecked=true;assertTrue(BrowserLinks.useDefault(app));toggle.isChecked=false;assertFalse(BrowserLinks.useDefault(app))}
  finally {BrowserLinks.setUseDefault(app,true)}
  menu.bind(false,true,{},{});assertTrue((0 until menu.childCount).none{menu.getChildAt(it) is Switch})
 }
 @Test fun chatLinksKeepTheirActualOwnerForBothKindsEvenWhenDefaultBrowserIsEnabled() {
  val app=RuntimeEnvironment.getApplication();BrowserLinks.setUseDefault(app,true)
  for(ghost in listOf(false,true)) {
   val token=if(ghost)BrowserPrivacy.openGhostSession() else BrowserPrivacy.openChatSession("routing-owner")
   var received:String?=null
   val target=object:SearchBridge.Target {
    override fun open(url:String,engine:String) {error("Chat link must not open an engine")}
    override fun openResult(url:String):Boolean {error("Owner must not downgrade to unowned result")}
    override fun openChatResult(url:String,chatSessionId:String):Boolean {assertEquals("https://example.org/chat",url);received=chatSessionId;return true}
   }
   SearchBridge.register(target)
   try {SearchSupport.chatResultBrowser(app,"https://example.org/chat",300,token);assertEquals(token,received);assertNull(shadowOf(app).nextStartedActivity)}
   finally {SearchBridge.unregister(target);BrowserPrivacy.closeChatSession(token)}
  }
 }
 @Test fun legacyOrAbsentBridgeUsesOnlyExplicitInternalActivityWithSameChatToken() {
  val app=RuntimeEnvironment.getApplication();val target=Target();SearchBridge.register(target);BrowserLinks.setUseDefault(app,true)
  val token=BrowserPrivacy.openChatSession("internal-owner")
  try {
   for(url in listOf("https://example.org/chat","http://example.org/chat")) {
    SearchSupport.chatResultBrowser(app,url,300,token)
    val intent=requireNotNull(shadowOf(app).nextStartedActivity)
    assertEquals(com.plasticbuild.ripple.WebViewActivity::class.java.name,intent.component!!.className)
    assertEquals(url,intent.getStringExtra("url"));assertEquals(token,intent.getStringExtra("chat_session_id"));assertNull(target.url)
   }
  } finally {SearchBridge.unregister(target);BrowserPrivacy.closeChatSession(token)}
 }
 @Test fun missingRetiredTokensAndUnsupportedSchemesNeverDowngradeToDefaultBrowser() {
  val app=RuntimeEnvironment.getApplication();val target=Target();SearchBridge.register(target);BrowserLinks.setUseDefault(app,true)
  val token=BrowserPrivacy.openGhostSession();BrowserPrivacy.closeGhostSession(token)
  try {
   SearchSupport.chatResultBrowser(app,"https://example.org/chat",300,token)
   SearchSupport.chatResultBrowser(app,"https://example.org/chat",300,null)
   val live=BrowserPrivacy.openChatSession("unsupported-owner")
   try {SearchSupport.chatResultBrowser(app,"javascript:alert(1)",300,live)}finally {BrowserPrivacy.closeChatSession(live)}
   assertNull(target.url);assertNull(shadowOf(app).nextStartedActivity)
  } finally {SearchBridge.unregister(target)}
 }
}
