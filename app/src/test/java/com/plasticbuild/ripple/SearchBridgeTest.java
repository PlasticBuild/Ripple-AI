package com.plasticbuild.ripple;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE)
public class SearchBridgeTest {
 @Test public void standaloneLumoRoutesOnlyItsOwnedUnsentComposerRatherThanExternalBrowser(){
  android.app.Application app=RuntimeEnvironment.getApplication();
  LumoSupport.endSession();
  String url;
  try{
   LumoSupport.prepareText(app,"Synthetic staged query",true);
   url=LumoSupport.currentUrl();
   LumoConversation chat=LumoSupport.INSTANCE.conversation$Ripple_app_debug(url);
   assertNotNull(chat);assertEquals(0,chat.getSubmitted());assertFalse(chat.getBusy());
   SearchBridge.openEngine(app,url,"Lumo");
   android.content.Intent opened=Shadow.<ShadowApplication>extract(app).getNextStartedActivity();
   assertNotNull(opened);
   assertEquals(NativeSearchActivity.class.getName(),opened.getComponent().getClassName());
   assertEquals(url,opened.getStringExtra("chat_url"));
   assertNull(opened.getData());
   assertTrue((opened.getFlags()&android.content.Intent.FLAG_ACTIVITY_NEW_TASK)!=0);
   assertEquals(0,chat.getSubmitted());assertFalse(chat.getBusy());
   assertNull(Shadow.<ShadowApplication>extract(app).getNextStartedActivity());
  }finally{LumoSupport.endSession();}
  SearchBridge.openEngine(app,url,"Lumo");
  assertNull(Shadow.<ShadowApplication>extract(app).getNextStartedActivity());
  SearchBridge.openEngine(app,"https://lumo.proton.me/guest#circle-synthetic-staged-query","Lumo");
  assertNull(Shadow.<ShadowApplication>extract(app).getNextStartedActivity());
 }
 @Test public void staleDisposalCannotClearNewTarget(){
  final String[] result={null};SearchBridge.Target first=(url,engine)->{throw new AssertionError("stale target");};SearchBridge.Target second=(url,engine)->{result[0]=engine+":"+url;};
  SearchBridge.register(first);SearchBridge.register(second);SearchBridge.unregister(first);SearchBridge.openEngine(null,"https://example.test/","Lumo");assertEquals("Lumo:https://example.test/",result[0]);SearchBridge.unregister(second);
 }
 @Test public void pausedOverlayDoesNotStealForegroundLinks(){
  SearchBridge.Target paused=new SearchBridge.Target(){
   public boolean isActive(){return false;}
   public void open(String url,String engine){throw new AssertionError("Paused overlay must not handle search");}
   public boolean openResult(String url){throw new AssertionError("Paused overlay must not handle result");}
  };
  SearchBridge.register(paused);
  try{assertFalse(SearchBridge.openResult("https://example.test/"));SearchBridge.openEngine(null,"https://example.test/","Google");}
  finally{SearchBridge.unregister(paused);}
 }
 @Test public void closingForegroundScreenRestoresStillRegisteredOverlay(){
  final String[] result={null};
  SearchBridge.Target overlay=(url,engine)->{result[0]="overlay";};
  SearchBridge.Target home=(url,engine)->{result[0]="home";};
  SearchBridge.register(overlay);SearchBridge.register(home);
  try{
   SearchBridge.openEngine(null,"https://example.test/","Google");assertEquals("home",result[0]);
   SearchBridge.unregister(home);
   SearchBridge.openEngine(null,"https://example.test/","Google");assertEquals("overlay",result[0]);
  }finally{SearchBridge.unregister(home);SearchBridge.unregister(overlay);}
 }
 @Test public void inactiveNewerTargetDoesNotHideActiveOlderTarget(){
  final boolean[] called={false};
  SearchBridge.Target active=new SearchBridge.Target(){public void open(String u,String e){}public boolean openResult(String u){called[0]=true;return true;}};
  SearchBridge.Target paused=new SearchBridge.Target(){public void open(String u,String e){}public boolean isActive(){return false;}};
  SearchBridge.register(active);SearchBridge.register(paused);
  try{assertTrue(SearchBridge.openResult("https://example.test/"));assertTrue(called[0]);}
  finally{SearchBridge.unregister(paused);SearchBridge.unregister(active);}
 }
}
