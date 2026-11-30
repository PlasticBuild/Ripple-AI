package com.google.mlkit.common.model;
import java.util.*;import com.google.android.gms.tasks.Task;import com.google.mlkit.nl.translate.TranslateRemoteModel;
public final class RemoteModelManager {
 public static final RemoteModelManager INSTANCE=new RemoteModelManager();public static int instances;
 public final Set<String> installed=Collections.synchronizedSet(new HashSet<String>());
 public final List<String> downloads=Collections.synchronizedList(new ArrayList<String>());
 public final List<String> checks=Collections.synchronizedList(new ArrayList<String>());
 public int inventory;
 public synchronized Task<Set<TranslateRemoteModel>> getDownloadedModels(Class<TranslateRemoteModel> cls){inventory++;Set<TranslateRemoteModel> found=new HashSet<>();for(String tag:installed)found.add(new TranslateRemoteModel.Builder(tag).build());return Task.result(found);}
 public volatile Task<Void> latest; public int active,maxActive,wifiConditions;
 public boolean nextBlocked,nextTimeout,nextFailure,verifyFailure;public int failAt=-1;
 public static RemoteModelManager getInstance(){instances++;return INSTANCE;}
 public synchronized Task<Boolean> isModelDownloaded(RemoteModel value){String tag=((TranslateRemoteModel)value).getLanguage();checks.add(tag);if(tag.equals("en"))throw new AssertionError("English must not request a model");return Task.result(installed.contains(tag));}
 public synchronized Task<Void> download(RemoteModel value,DownloadConditions conditions){
  final String tag=((TranslateRemoteModel)value).getLanguage();downloads.add(tag);if(!conditions.wifi)throw new AssertionError("cellular downloads allowed");wifiConditions++;
  active++;maxActive=Math.max(active,maxActive);if(active>1)throw new AssertionError("parallel downloads");
  Task<Void> t=new Task<Void>();t.blocked=nextBlocked;t.timeout=nextTimeout;
  if(nextFailure||downloads.size()==failAt)t.error=new IllegalStateException("fixture storage unavailable");
  final boolean verify=!verifyFailure;
  t.onComplete=new Runnable(){public void run(){synchronized(RemoteModelManager.this){active--;if(verify&&latest.error==null)installed.add(tag);}}};
  latest=t;nextBlocked=nextTimeout=nextFailure=false;return t;
 }
 public synchronized void reset(){installed.clear();downloads.clear();checks.clear();active=maxActive=wifiConditions=0;nextBlocked=nextTimeout=nextFailure=verifyFailure=false;failAt=-1;latest=null;instances=0;inventory=0;}
}