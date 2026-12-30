package com.plasticbuild.ripple;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.*;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.*;
import com.google.mlkit.nl.translate.*;
import java.util.*;
import java.util.concurrent.*;

/** Explicit translation-pack actions. SDK operations never run on the UI thread. */
public final class LanguagePacks {
 private static final Object LOCK=OfflinePacks.LOCK;
 private enum Operation { INSTALL, REDOWNLOAD, DELETE }
 private static final String REQUESTED="requested_models";
 static final String REVISION="pack_revision";
 private static String activeTag,activeAction;
 private static final Executor FINISH=command->{Thread t=new Thread(command,"circle-pack-finish");t.setDaemon(true);t.start();};
 private LanguagePacks(){}
 public static final class Pack {
  public final String tag,name;public final boolean installed;
  Pack(String tag,boolean installed){this.tag=tag;this.installed=installed;name=new Locale(tag).getDisplayLanguage(Locale.ENGLISH);}
 }
 public static boolean busy(){synchronized(LOCK){return activeTag!=null;}}
 public static String action(String tag){synchronized(LOCK){return tag.equals(activeTag)?activeAction:null;}}
 public static String error(Context c,String tag){return OfflinePacks.preferences(c).getString("pack_error_"+tag,"");}

 /** One SDK inventory query, without a network request or 58 individual awaits. */
 public static List<Pack> list(Context caller)throws Exception {
  Context app=caller.getApplicationContext();TranslationEngine.initialize(app);
  Set<TranslateRemoteModel> models=Tasks.await(RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel.class),20,TimeUnit.SECONDS);
  Set<String> installed=new HashSet<>();for(TranslateRemoteModel model:models)installed.add(model.getLanguage());
  // Completes an explicit download that finished after the previous process exited.
  reconcileDownloaded(app,installed);
  Set<String> tags=new LinkedHashSet<>();for(String tag:TranslateLanguage.getAllLanguages()){
   String language=TranslateLanguage.fromLanguageTag(tag);if(language!=null && !TranslateLanguage.ENGLISH.equals(language))tags.add(language);
  }
  List<Pack> packs=new ArrayList<>();for(String tag:tags)packs.add(new Pack(tag,installed.contains(tag)));
  Collections.sort(packs,(a,b)->{int order=a.name.compareToIgnoreCase(b.name);return order==0?a.tag.compareTo(b.tag):order;});
  return Collections.unmodifiableList(packs);
 }

 // An Android download can finish after we have already shown a failure. Only
 // retire explicit requests confirmed by the SDK. Preserve deletion errors and
 // declined downloads, and never race a newer operation for the same language.
 static void reconcileDownloaded(Context app,Set<String> installed) {
  synchronized(LOCK){
   SharedPreferences prefs=OfflinePacks.preferences(app);
   Set<String> requested=new HashSet<>(prefs.getStringSet(REQUESTED,Collections.<String>emptySet()));
   for(String tag:requested)if(installed.contains(tag) && !tag.equals(activeTag)){
    OfflinePacks.setUserRemoved(app,tag,false);
    setRequested(app,tag,false);
    prefs.edit().remove("pack_error_"+tag).apply();
   }
  }
 }
 public static boolean install(Context c,String tag){return begin(c,tag,Operation.INSTALL);}
 public static boolean delete(Context c,String tag){return begin(c,tag,Operation.DELETE);}
 public static boolean redownload(Context c,String tag){return begin(c,tag,Operation.REDOWNLOAD);}
 private static boolean begin(Context caller,String tag,Operation operation){
  String language=TranslateLanguage.fromLanguageTag(tag);
  if(language==null || TranslateLanguage.ENGLISH.equals(language))return false;
  final Context app=caller.getApplicationContext();
  synchronized(LOCK){
   if(activeTag!=null || !OfflinePacks.individualActionAllowed())return false;
   if(operation!=Operation.INSTALL && !OfflinePacks.ready(app))return false;
   activeTag=language;activeAction=operation==Operation.DELETE?"Deleting…":"Downloading on Wi-Fi…";
   OfflinePacks.preferences(app).edit().putString("pack_error_"+language,"").apply();changed(app);
   Thread worker=new Thread(()->operate(app,language,operation),"circle-language-pack");worker.setDaemon(true);
   try{worker.start();}catch(RuntimeException e){finish(app,language,e);return false;}
   return true;
  }
 }

 private static void operate(Context app,String tag,Operation operation){
  boolean previouslyRemoved=OfflinePacks.isUserRemoved(app,tag),deleted=false;
  try{
   // Never destroy a usable pack before finding out that redownload is offline.
   if(operation!=Operation.DELETE && !wifi(app))throw new IllegalStateException("Connect to Wi-Fi to download this pack.");
   TranslationEngine.initialize(app);
   TranslateRemoteModel model=new TranslateRemoteModel.Builder(tag).build();RemoteModelManager manager=RemoteModelManager.getInstance();
   // A list row may be stale if translation installed the model in the meantime.
   // A plain Download never enters the destructive repair path.
   boolean installed=Tasks.await(manager.isModelDownloaded(model),20,TimeUnit.SECONDS);
   if(operation==Operation.INSTALL && installed){
    OfflinePacks.setUserRemoved(app,tag,false);setRequested(app,tag,false);finish(app,tag,null);return;
   }
   if(operation==Operation.DELETE || (operation==Operation.REDOWNLOAD && installed)){
    OfflinePacks.setUserRemoved(app,tag,true);
    if(installed){
     Tasks.await(manager.deleteDownloadedModel(model),30,TimeUnit.SECONDS);
     if(Tasks.await(manager.isModelDownloaded(model),20,TimeUnit.SECONDS))throw new IllegalStateException("This pack could not be deleted. Try again.");
    }
    deleted=true;
    if(operation==Operation.DELETE){setRequested(app,tag,false);finish(app,tag,null);return;}
   }
   setRequested(app,tag,true);
   Task<Void> task=PackDownloadRecovery.start(()->manager.download(model,new DownloadConditions.Builder().requireWifi().build()));
   // Keep the action busy until the SDK task completes, even if Wi-Fi disappears.
   // No timeout/retry can launch a duplicate or delete an in-flight download.
   task.addOnCompleteListener(FINISH,completed->{
    Exception failure=null;
    try{
     if(!completed.isSuccessful())throw new ExecutionException(completed.getException());
     if(!Tasks.await(manager.isModelDownloaded(model),20,TimeUnit.SECONDS))throw new IllegalStateException("The downloaded pack could not be verified. Try again.");
     OfflinePacks.setUserRemoved(app,tag,false);setRequested(app,tag,false);
    }catch(Exception e){failure=e;if(e instanceof InterruptedException)Thread.currentThread().interrupt();}
    finish(app,tag,failure);
   });
   // Two bounded milestones, no polling. The callback alone releases ownership.
   for(int seconds:new int[]{12,33}){
    try { Tasks.await(task,seconds,TimeUnit.SECONDS);break; }
    catch(TimeoutException slow){
     if(task.isComplete())break;
     boolean late=seconds==33;
     if(TranslationEngine.pausedPack(app,tag,"en",late)!=null){reportDelayed(app,tag,task);break;}
     if(late)reportProgress(app,tag,task,"Still downloading. You can close this screen and check back later.");
    }catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
    catch(ExecutionException | RuntimeException ignored){break;}
   }
  }catch(Exception e){
   if(e instanceof InterruptedException)Thread.currentThread().interrupt();
   if(!deleted && operation!=Operation.INSTALL)OfflinePacks.setUserRemoved(app,tag,previouslyRemoved);
   finish(app,tag,e);
  }
 }

 static void reportDelayed(Context app,String tag,Task<Void> task) {
  reportProgress(app,tag,task,"Download delayed. Check Wi-Fi. You can close this screen while Android retries.");
 }
 private static void reportProgress(Context app,String tag,Task<Void> task,String message) {
  synchronized(LOCK){
   if(task.isComplete() || !tag.equals(activeTag))return;
   activeAction=message;
   changed(app);
  }
 }

 private static void finish(Context app,String tag,Exception failure){
  synchronized(LOCK){
   if(failure!=null)OfflinePacks.preferences(app).edit().putString("pack_error_"+tag,message(failure)).apply();
   if(tag.equals(activeTag)){activeTag=null;activeAction=null;OfflinePacks.individualActionFinished(app);}
   changed(app);
  }
 }
 static String message(Throwable e){
  for(int i=0;i<8 && e.getCause()!=null;i++)e=e.getCause();
  String s=e.getMessage();
  if("No existing model file".equalsIgnoreCase(s))
   return "The language pack could not be downloaded. Check Wi-Fi, VPN or DNS settings, then tap Retry.";
  if(e instanceof TimeoutException)return "The language pack is taking too long. Check Wi-Fi and try again.";
  if(s==null || s.trim().isEmpty())s=e.getClass().getSimpleName();
  return s.length()>160?s.substring(0,160):s;
 }
 private static void changed(Context app){SharedPreferences p=OfflinePacks.preferences(app);p.edit().putInt(REVISION,p.getInt(REVISION,0)+1).apply();}
 private static void setRequested(Context app,String tag,boolean requested){
  synchronized(LOCK){SharedPreferences p=OfflinePacks.preferences(app);Set<String> tags=new HashSet<>(p.getStringSet(REQUESTED,Collections.<String>emptySet()));if(requested?tags.add(tag):tags.remove(tag))p.edit().putStringSet(REQUESTED,tags).apply();}
 }
 private static boolean wifi(Context app){
  ConnectivityManager cm=(ConnectivityManager)app.getSystemService(Context.CONNECTIVITY_SERVICE);Network n=cm==null?null:cm.getActiveNetwork();NetworkCapabilities c=n==null?null:cm.getNetworkCapabilities(n);
  return OfflinePacks.hasWifi(c);
 }
}
