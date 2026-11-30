package com.plasticbuild.ripple;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.common.sdkinternal.MlKitContext;
import com.google.mlkit.nl.translate.*;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Shared by screen translation and selected-text translation. No web translation API. */
public final class TranslationEngine {
    public interface Progress { void show(String message); }
    /** The caller/parse scope and real SDK tasks must both retire before closing a client.
     * Cancellation of an await is not cancellation of MLKit's underlying work.
     */
    static final class TaskLease implements AutoCloseable {
        private Object retained;
        private Runnable cleanup;
        private int pending;
        private boolean closing,retired;
        TaskLease(Object retained,Runnable cleanup) {
            if(cleanup==null)throw new NullPointerException("Missing client cleanup");
            this.retained=retained;this.cleanup=cleanup;
        }
        <T> Task<T> track(Task<T> task) {
            synchronized(this) {
                if(closing)throw new IllegalStateException("Translation client retired");
                pending++;
            }
            task.addOnCompleteListener(Runnable::run,ignored->finished());
            return task;
        }
        private void finished() {
            Runnable action;
            synchronized(this) { pending--;action=takeCleanup(); }
            release(action);
        }
        private Runnable takeCleanup() {
            if(!closing || pending!=0 || cleanup==null)return null;
            Runnable action=cleanup;cleanup=null;return action;
        }
        private void release(Runnable action) {
            if(action==null)return;
            final Object held;
            synchronized(this) { held=retained; }
            try { action.run(); }
            finally {
                java.lang.ref.Reference.reachabilityFence(held);
                synchronized(this) {retained=null;retired=true;notifyAll();}
            }
        }
        @Override public void close() {
            Runnable action;
            synchronized(this) { closing=true;action=takeCleanup(); }
            release(action);
        }
        /** Blocking screen workers cannot start a successor while an old SDK task still reads. */
        void closeAndAwait() {
            boolean interrupted=Thread.interrupted();
            try {
                close();
                synchronized(this) {
                    while(!retired)try { wait(); }
                    catch(InterruptedException ignored) { interrupted=true; }
                }
            } finally { if(interrupted)Thread.currentThread().interrupt(); }
        }
    }
    public static void initialize(Context c) { MlKitContext.initializeIfNeeded(c.getApplicationContext()); }
    public static Translator prepare(Context context,String language,Progress progress)throws Exception {
        return prepare(context,language,TranslateLanguage.ENGLISH,progress);
    }
    public static Translator prepare(Context context,String source,String target,Progress progress)throws Exception {
        Translator client=Translation.getClient(new TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build());
        Task<Void> preparation=null;
        boolean success=false;
        try {
            boolean available=true;
            for(String tag:new String[]{source,target}) {
                if(TranslateLanguage.ENGLISH.equals(tag))continue;
                TranslateRemoteModel model=new TranslateRemoteModel.Builder(tag).build();
                boolean installed=Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(model),20,TimeUnit.SECONDS);
                if(!installed && OfflinePacks.isUserRemoved(context,tag))throw new IllegalStateException(
                    "The "+new Locale(tag).getDisplayLanguage(Locale.ENGLISH)+" pack was deleted. Open Language packs in settings to redownload it.");
                available &= installed;
            }
            String pair=new Locale(source).getDisplayLanguage(Locale.ENGLISH)+" to "+new Locale(target).getDisplayLanguage(Locale.ENGLISH);
            if(!available){
                if(OfflinePacks.ready(context)){OfflinePacks.invalidate(context);OfflinePackJob.ensure(context);}
                ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkCapabilities network=cm==null?null:cm.getNetworkCapabilities(cm.getActiveNetwork());
                if(network==null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))throw new IllegalStateException("Models for "+pair+" are not installed. Connect once to download them, then use offline.");
                progress.show("Downloading models for "+pair+". Keep this screen open.");
                preparation=client.downloadModelIfNeeded(new DownloadConditions.Builder().build());
                Tasks.await(preparation,300,TimeUnit.SECONDS);
            }else progress.show("Translating "+pair+" on this device...");
            success=true;return client;
        }finally{if(!success){
            if(preparation!=null && !preparation.isComplete()) {
                TaskLease lifetime=new TaskLease(null,client::close);
                lifetime.track(preparation);lifetime.close();
            } else client.close();
        }}
    }
    public static String failure(String stage,Throwable e) {
        Throwable cause=e;
        for(int i=0;i<8 && cause.getCause()!=null;i++)cause=cause.getCause();
        String message=cause.getMessage();
        if(cause instanceof java.util.concurrent.TimeoutException)message="Taking too long. Check the connection if a model is downloading, then retry.";
        if(message==null || message.trim().isEmpty())message=cause.getClass().getSimpleName();
        if(message.length()>240)message=message.substring(0,240);
        return stage+": "+message;
    }
}
