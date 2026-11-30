package com.plasticbuild.ripple;
import android.content.*;import android.net.*;import com.google.mlkit.nl.translate.*;import com.google.mlkit.common.model.*;import com.google.android.gms.tasks.*;
import java.lang.reflect.*;import java.util.*;import java.util.concurrent.*;
public class OfflinePacksTest {
 @org.junit.Test public void orchestratesOfflinePacks() throws Exception { main(new String[0]); }
 static int tests;static RemoteModelManager models=RemoteModelManager.INSTANCE;
 static synchronized void check(boolean value,String message){tests++;if(!value)throw new AssertionError("Check "+tests+": "+message);}
 static final class Prefs implements SharedPreferences {
  final Map<String,Object> values=new HashMap<String,Object>();final List<String> states=new ArrayList<String>();boolean commitWorks=true;
  public synchronized boolean getBoolean(String k,boolean d){Object v=values.get(k);return v==null?d:(Boolean)v;}
  public synchronized int getInt(String k,int d){Object v=values.get(k);return v==null?d:(Integer)v;}
  public synchronized String getString(String k,String d){Object v=values.get(k);return v==null?d:(String)v;}
  public synchronized Set<String> getStringSet(String k,Set<String> d){Object v=values.get(k);return v==null?d:new HashSet<String>((Set<String>)v);}
  public Editor edit(){return new Editor(){final Map<String,Object> updates=new HashMap<String,Object>();public Editor putBoolean(String k,boolean v){updates.put(k,v);return this;}public Editor putInt(String k,int v){updates.put(k,v);return this;}public Editor putString(String k,String v){updates.put(k,v);return this;}public Editor putStringSet(String k,Set<String> v){updates.put(k,new HashSet<String>(v));return this;}public void apply(){synchronized(Prefs.this){values.putAll(updates);states.add(getString("state","")+":"+getInt("done",0));}}public boolean commit(){apply();return commitWorks;}};}
 }
 static final class App extends Context {
  final Prefs prefs;final ConnectivityManager network=new ConnectivityManager();int serviceReads;
  App(){this(new Prefs());}App(Prefs p){prefs=p;}
  public Context getApplicationContext(){return this;}
  public SharedPreferences getSharedPreferences(String name,int mode){if(!name.equals("circle_offline_packs"))throw new AssertionError("unstable preference name");return prefs;}
  public Object getSystemService(String name){serviceReads++;return network;}
 }
 static final class Activity extends Context {
  final App app;Activity(App a){app=a;}public Context getApplicationContext(){return app;}
  public SharedPreferences getSharedPreferences(String n,int m){throw new AssertionError("Activity preferences retained");}
  public Object getSystemService(String n){throw new AssertionError("Activity service retained");}
 }
 static Object field(String name)throws Exception {Field f=OfflinePacks.class.getDeclaredField(name);f.setAccessible(true);return f.get(null);}
 static void field(String name,Object value)throws Exception {Field f=OfflinePacks.class.getDeclaredField(name);f.setAccessible(true);f.set(null,value);}
 static void until(Callable<Boolean> condition,String why)throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(!condition.call()){if(System.nanoTime()>end)throw new AssertionError("Timed out: "+why);Thread.sleep(2);}}
 static void idle()throws Exception {until(new Callable<Boolean>(){public Boolean call()throws Exception{return !(Boolean)field("running");}},"worker finish");}
 static void reset()throws Exception {OfflinePacks.pause();idle();field("pendingDownload",null);field("stopping",false);field("restartAfterStop",false);field("paused",false);models.reset();Tasks.timeouts.clear();TranslationEngine.initialized=null;TranslationEngine.initializations=0;TranslationEngine.gate=null;}
 static Set<String> tags(){Set<String> out=new LinkedHashSet<String>(TranslateLanguage.getAllLanguages());out.remove("en");return out;}
 static void finish(App app)throws Exception {until(new Callable<Boolean>(){public Boolean call(){return OfflinePacks.ready(app);}},"setup ready");idle();}
 static Task<Void> held()throws Exception {until(new Callable<Boolean>(){public Boolean call(){return models.latest!=null&&models.latest.waits>0;}},"blocked download await");return models.latest;}
 static void restartProcessState()throws Exception {OfflinePacks.pause();idle();field("pendingDownload",null);field("stopping",false);field("restartAfterStop",false);field("paused",false);}
 public static void main(String[] args)throws Exception {
  check(TranslateLanguage.getAllLanguages().size()==59,"pinned language roster count");check(tags().size()==58&&tags().contains("tr"),"58 packs include Turkish");
  reset();App staleFailure=new App();staleFailure.prefs.edit().putString("state","failed").putString("error","old failure").apply();TranslationEngine.gate=new CountDownLatch(1);
  OfflinePacks.start(staleFailure);until(new Callable<Boolean>(){public Boolean call(){return TranslationEngine.initializations==1;}},"worker initializer gate");
  check(!OfflinePacks.failed(staleFailure)&&OfflinePacks.status(staleFailure).startsWith("Preparing"),"Job immediately sees Preparing instead of stale Failed before worker SDK initialization finishes");
  TranslationEngine.gate.countDown();finish(staleFailure);
  reset();App app=new App();Activity activity=new Activity(app);OfflinePacks.start(activity);finish(app);
  check(OfflinePacks.preferences(activity)==app.prefs,"stable app-context preferences exposed for Job/UI listeners");
  check(new HashSet<String>(models.downloads).equals(tags()),"exact full canonical roster");check(models.downloads.size()==58,"one download per pack");
  check(models.maxActive==1&&models.wifiConditions==58,"sequential Wi-Fi-only downloads");check(TranslationEngine.initialized==app,"application context initialization");
  check(app.network.callback==null&&app.network.registrations==app.network.unregistrations,"callback removed on completion");
  for(int i=0;i<=58;i++)check(app.prefs.states.contains("preparing:"+i),"published progress "+i);
  check(app.prefs.getInt("done",0)==58&&OfflinePacks.status(app).equals("Ready for offline translation"),"persisted ready status");
  int instances=RemoteModelManager.instances,reads=app.serviceReads,checkCount=models.checks.size();
  for(int i=0;i<20;i++){OfflinePacks.start(activity);OfflinePacks.retry(activity);check(OfflinePacks.ready(activity),"ready flag fast path");OfflinePacks.status(activity);}
  check(instances==RemoteModelManager.instances&&reads==app.serviceReads&&checkCount==models.checks.size(),"normal launch/status never check SDK/network");
  models.installed.remove("tr");int downloads=models.downloads.size();OfflinePacks.invalidate(activity);finish(app);
  check(models.downloads.size()==downloads+1&&models.downloads.get(downloads).equals("tr"),"missing pack recovery checks installed and downloads only missing");

  reset();app=new App();app.network.caps.transport=0;models.installed.addAll(tags());OfflinePacks.start(app);finish(app);
  check(models.downloads.isEmpty()&&models.checks.isEmpty()&&models.inventory==1,"all installed succeeds with one inventory query and no per-pack queries or Wi-Fi");

  reset();app=new App();app.prefs.edit().putStringSet("user_removed_models",Collections.singleton("tr")).apply();OfflinePacks.start(app);finish(app);
  check(models.inventory==1&&models.downloads.size()==57&&!models.downloads.contains("tr"),"bulk inventory respects explicitly deleted Turkish pack");
  check(OfflinePacks.isUserRemoved(app,"tr")&&app.prefs.getInt("done",0)==57,"deleted intent and installed count survive setup completion");

  reset();app=new App();app.network.caps.transport=NetworkCapabilities.TRANSPORT_ETHERNET;models.installed.add("tr");models.installed.add("zh");OfflinePacks.start(app);idle();
  check(!OfflinePacks.ready(app)&&OfflinePacks.status(app).startsWith("Waiting for Wi-Fi"),"Ethernet is not Wi-Fi");
  check(app.prefs.getInt("done",0)==2&&models.downloads.isEmpty(),"existing packs late in roster counted before waiting");
  check(app.network.callback!=null&&app.network.maxListeners==1,"one resumable application callback");
  int before=models.checks.size();app.network.transport(0);check(models.checks.size()==before,"cellular callback does not busy-loop");
  app.network.transport(NetworkCapabilities.TRANSPORT_WIFI);finish(app);
  check(models.downloads.size()==56&&!models.downloads.contains("tr")&&!models.downloads.contains("zh"),"Wi-Fi availability automatically resumes");

  reset();app=new App();app.network.caps.validated=false;models.installed.add("tr");OfflinePacks.start(app);idle();
  check(!OfflinePacks.ready(app)&&OfflinePacks.status(app).startsWith("Waiting for Wi-Fi"),"captive Wi-Fi waits instead of starting downloads");
  check(models.downloads.isEmpty()&&app.prefs.getInt("done",0)==1,"captive portal preserves installed packs without downloading");
  check(app.network.callback!=null&&app.network.maxListeners==1,"portal wait has one passive callback and no running worker");
  int portalStarts=TranslationEngine.initializations;app.network.validated(false);
  check(TranslationEngine.initializations==portalStarts&&models.downloads.isEmpty(),"unvalidated capability events do not restart setup");
  app.network.validated(true);finish(app);
  check(models.downloads.size()==57&&!models.downloads.contains("tr"),"portal sign-in resumes only missing packs");
  check(app.network.callback==null&&app.network.registrations==app.network.unregistrations,"portal recovery removes network listener after completion");

  reset();app=new App();models.failAt=4;OfflinePacks.start(app);idle();
  check(OfflinePacks.failed(app)&&!OfflinePacks.ready(app)&&app.prefs.getInt("done",0)==3,"partial error persists 3 verified packs");
  check(OfflinePacks.status(app).contains("Retry")&&app.network.callback==null,"failure exposes retry and releases callback");
  Prefs saved=app.prefs;restartProcessState();app=new App(saved);models.failAt=-1;OfflinePacks.start(app);finish(app);
  check(models.downloads.size()==59&&models.installed.size()==58,"new process/app resumes partial installation automatically");

  reset();app=new App();models.nextTimeout=true;OfflinePacks.start(app);idle();Task<Void> pending=models.latest;
  check(OfflinePacks.failed(app)&&!pending.isComplete()&&models.active==1,"timeout retains uncancellable SDK task");
  OfflinePacks.retry(app);idle();check(models.downloads.size()==1&&pending.waits==2,"retry awaits same pending task without duplicate request");
  pending.finish();OfflinePacks.retry(app);finish(app);check(models.downloads.size()==58&&models.maxActive==1,"finished timed-out pack reused");

  reset();app=new App();models.nextTimeout=true;OfflinePacks.start(app);idle();models.latest.fail(new IllegalStateException("late fixture failure"));
  OfflinePacks.retry(app);finish(app);check(models.downloads.size()==59,"late failed timeout needs only one retry");

  reset();app=new App();models.verifyFailure=true;OfflinePacks.start(app);idle();
  check(OfflinePacks.failed(app)&&!OfflinePacks.ready(app)&&app.prefs.getInt("done",0)==0,"success task without installed pack cannot mark ready");
  models.verifyFailure=false;OfflinePacks.retry(app);finish(app);check(models.installed.size()==58,"verification failure is retryable");

  reset();app=new App();models.nextBlocked=true;long started=System.nanoTime();OfflinePacks.start(new Activity(app));check(System.nanoTime()-started<TimeUnit.MILLISECONDS.toNanos(500),"launch is nonblocking");pending=held();
  List<Thread> calls=new ArrayList<Thread>();final App concurrent=app;
  for(int i=0;i<30;i++){Thread t=new Thread(new Runnable(){public void run(){OfflinePacks.start(concurrent);}});calls.add(t);t.start();}
  for(Thread t:calls)t.join();check(models.downloads.size()==1&&TranslationEngine.initializations==1,"concurrent launches share one worker");
  ConnectivityManager.NetworkCallback stale=app.network.lastCallback;OfflinePacks.pause();idle();
  check(!OfflinePacks.failed(app)&&!pending.isComplete()&&app.network.callback==null,"job pause releases wait/callback without cancelling SDK task or failing setup");
  stale.onAvailable(app.network.active);check(models.downloads.size()==1&&!(Boolean)field("running"),"stale callback cannot resume a paused job");
  pending.finish();check(!OfflinePacks.ready(app),"paused manager does not publish completion automatically");
  OfflinePacks.start(app);finish(app);check(models.downloads.size()==58&&models.maxActive==1,"explicit resumed job reuses completed in-flight pack");

  reset();app=new App();models.nextBlocked=true;OfflinePacks.start(app);pending=held();OfflinePacks.pause();OfflinePacks.start(app);
  final Task<Void> queued=pending;until(new Callable<Boolean>(){public Boolean call(){return queued.waits>=2;}},"queued restart reawait");
  check(models.downloads.size()==1&&models.maxActive==1,"start during stop queues a single restart");pending.finish();finish(app);

  reset();app=new App();models.nextBlocked=true;OfflinePacks.start(app);pending=held();app.network.transport(0);
  check(OfflinePacks.status(app).startsWith("Waiting for Wi-Fi"),"Wi-Fi loss during pack updates state");pending.finish();idle();
  check(models.downloads.size()==1&&app.network.callback!=null,"no new pack starts on cellular after loss");app.network.transport(NetworkCapabilities.TRANSPORT_WIFI);finish(app);
  check(models.downloads.size()==58,"Wi-Fi return resumes remaining packs");

  reset();app=new App();app.prefs.commitWorks=false;OfflinePacks.start(app);idle();
  check(!OfflinePacks.ready(app)&&OfflinePacks.failed(app),"failed completed-state persistence stays retryable");
  app.prefs.commitWorks=true;OfflinePacks.retry(app);finish(app);check(models.downloads.size()==58,"state-save retry does not redownload installed models");
  check(Tasks.timeouts.contains(20L)&&Tasks.timeouts.size()>=58,"model checks bounded to 20 seconds");
  for(Long timeout:Tasks.timeouts)check(timeout==20L||timeout==300L,"only bounded awaits");
  OfflinePacks.pause();
  System.out.println("PASS: "+tests+" actual OfflinePacks orchestration checks: pinned 58-pack roster, Wi-Fi-only sequential setup, already-installed skip, resume/retry, bounded uncancellable-task reuse, nonblocking/concurrent launch, JobService pause/queued restart, progress persistence, cleanup and completed fast path. Network/downloads simulated.");
 }
}
