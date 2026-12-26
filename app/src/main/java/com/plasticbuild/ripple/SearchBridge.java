package com.plasticbuild.ripple;
import android.content.Context;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
/** The most recently registered visible screen owns routing; no activity is retained globally. */
public final class SearchBridge {
 public interface Target {
  void open(String url,String engine);
  default boolean openText(String text,String engine,String quietContext){return false;}
  default boolean openResult(String url){return false;}
  default boolean openChatResult(String url,String chatSessionId){return false;}
  default boolean isActive(){return true;}
  default boolean ghostSelection(){return false;}
 }
 private static final ArrayList<WeakReference<Target>> targets=new ArrayList<>();
 private SearchBridge(){}
 public static synchronized void register(Target target){
  unregister(target);
  if(target!=null)targets.add(new WeakReference<>(target));
 }
 public static synchronized void unregister(Target target){
  for(int i=targets.size()-1;i>=0;i--){Target value=targets.get(i).get();if(value==null||value==target)targets.remove(i);}
 }
 static synchronized Target current(){
  for(int i=targets.size()-1;i>=0;i--){
   Target value=targets.get(i).get();
   if(value==null)targets.remove(i);
   else if(value.isActive())return value;
  }
  return null;
 }
 public static void openText(Context context,String text,String engine){openText(context,text,engine,null);}
 public static void openText(Context context,String text,String engine,String quietContext){
  Target target=current();
  if(target!=null){
   if(target.openText(text,engine,quietContext))return;
   if(CaptureProviderRoutes.isCustomId(engine)){
    android.widget.Toast.makeText(context,"This agent cannot use the current selection. Your chat is kept.",android.widget.Toast.LENGTH_LONG).show();return;
   }
   try{
    String url=SearchSupport.prepareTextRoute(context,engine,text,quietContext);
    if(url!=null)target.open(url,engine);
   }catch(Exception unavailable){android.widget.Toast.makeText(context,"This agent is unavailable. Your selection is kept; choose another agent.",android.widget.Toast.LENGTH_LONG).show();}
  }else if(context!=null)TextSearchResultsActivity.open(context,text,engine,quietContext);
 }
 public static void open(Context context,String url){openEngine(context,url,"Google");}
 public static void openEngine(Context context,String url,String engine){
  Target target=current();if(target!=null){target.open(url,engine);return;}
  if(context==null)return;
  if(CaptureProviderRoutes.ownsNative(engine,url)){NativeSearchActivity.open(context,url);return;}
  if(CaptureProviderRoutes.nativeProvider(engine)!=null){
   android.widget.Toast.makeText(context,"This chat is unavailable. Choose the agent again to start a new search.",android.widget.Toast.LENGTH_LONG).show();return;
  }
  SearchSupport.browser(context,url);
 }
 public static boolean openResult(String url){Target target=current();return target!=null&&target.openResult(url);}
 public static boolean openChatResult(String url,String chatSessionId){
  if(chatSessionId==null||!BrowserPrivacy.INSTANCE.isSessionActive(chatSessionId))return false;
  Target target=current();return target!=null&&target.openChatResult(url,chatSessionId);
 }
}
