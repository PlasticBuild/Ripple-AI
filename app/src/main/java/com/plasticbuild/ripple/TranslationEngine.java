package com.plasticbuild.ripple;

import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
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

    /** Splitting a table must never multiply the caller's time limit. */
    static String translate(LocalTranslationText text, Translator client, TaskLease lease, long seconds)
            throws InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        return text.translated(part -> {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new java.util.concurrent.TimeoutException();
            return Tasks.await(lease.track(client.translate(part)), remaining, TimeUnit.NANOSECONDS);
        });
    }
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
    // A UI timeout does not cancel Android's download. Only the client that started
    // the SDK task must stay alive when a caller stops waiting. No capture, text,
    // progress listener or completed task is stored here.
    static final class PackDownloads {
        private final java.util.Map<String,Task<Void>> pending=new java.util.HashMap<>();
        synchronized Task<Void> joinOrStart(String source,String target,TaskLease owner,
                                             java.util.function.Supplier<Task<Void>> start) {
            String key=source.toLowerCase(Locale.ROOT)+":"+target.toLowerCase(Locale.ROOT);
            Task<Void> current=pending.get(key);
            if(current!=null && !current.isComplete())return current;
            Task<Void> created=owner.track(start.get());
            pending.put(key,created);
            created.addOnCompleteListener(Runnable::run,done->{
                synchronized(PackDownloads.this) {
                    if(pending.get(key)==done)pending.remove(key);
                }
            });
            return created;
        }
    }
    private static final PackDownloads downloads=new PackDownloads();
    // One SDK request. Only wake on completion or a status milestone while the UI is waiting.
    static void awaitPack(Task<Void> task, String pair, Progress progress, long firstMs, long secondMs, long totalMs)
            throws Exception {
        awaitPack(task,pair,progress,firstMs,secondMs,totalMs,late->null);
    }
    static void awaitPack(Task<Void> task, String pair, Progress progress, long firstMs, long secondMs, long totalMs,
                          java.util.function.Function<Boolean,String> pausedReason) throws Exception {
        try {
            Tasks.await(task, firstMs, TimeUnit.MILLISECONDS);
            return;
        } catch (java.util.concurrent.TimeoutException slow) {
            String paused=pausedReason.apply(false);
            if(paused!=null && !task.isComplete())throw new java.io.IOException(paused);
            progress.show("Waiting for the "+pair+" language pack. Translation will start automatically.");
        }
        try {
            Tasks.await(task, secondMs-firstMs, TimeUnit.MILLISECONDS);
            return;
        } catch (java.util.concurrent.TimeoutException slow) {
            String paused=pausedReason.apply(true);
            if(paused!=null && !task.isComplete())throw new java.io.IOException(paused);
            progress.show("Still waiting for "+pair+". Check your connection or close this panel and try again later.");
        }
        Tasks.await(task, totalMs-secondMs, TimeUnit.MILLISECONDS);
    }
    // Optional, app-scoped diagnostics. Let ML Kit own installation, backoff and verification.
    // Unrecognized download formats, other languages and unavailable queries use normal waiting.
    static boolean matchesPack(Uri uri,String source,String target) {
        if(uri==null || !"https".equals(uri.getScheme()) || !"redirector.gvt1.com".equals(uri.getHost()) ||
           uri.getPath()==null || !uri.getPath().startsWith("/edgedl/translate/offline/"))return false;
        String file=uri.getLastPathSegment();
        return ("en_"+source+".zip").equals(file) || ("en_"+target+".zip").equals(file);
    }
    static String waitingHint(int status,int reason,long bytes,boolean late) {
        if(status==DownloadManager.STATUS_PAUSED) {
            if(reason==DownloadManager.PAUSED_QUEUED_FOR_WIFI)
                return "Waiting for Wi-Fi. Connect to Wi-Fi, then tap Retry.";
            if(reason==DownloadManager.PAUSED_WAITING_FOR_NETWORK)
                return "The language pack needs a connection. Reconnect, then tap Retry.";
            if(reason==DownloadManager.PAUSED_WAITING_TO_RETRY && bytes==0)
                return "Android paused the language download and will retry. Check your connection or try another network.";
        }
        if(late && bytes==0 && (status==DownloadManager.STATUS_PENDING || status==DownloadManager.STATUS_RUNNING ||
                status==DownloadManager.STATUS_PAUSED))
            return "The language pack has not started downloading. Check your connection and tap Retry.";
        return null;
    }
    static String pausedPack(Context context,String source,String target,boolean late) {
        try {
            DownloadManager manager=context.getSystemService(DownloadManager.class);
            if(manager==null)return null;
            int active=DownloadManager.STATUS_PAUSED|DownloadManager.STATUS_RUNNING|DownloadManager.STATUS_PENDING;
            try(Cursor rows=manager.query(new DownloadManager.Query().setFilterByStatus(active))) {
                if(rows==null)return null;
                while(rows.moveToNext()) {
                    String uri=rows.getString(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_URI));
                    if(uri==null || !matchesPack(Uri.parse(uri),source,target))continue;
                    return waitingHint(rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                        rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
                        rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),late);
                }
            }
        } catch(RuntimeException ignored) { /* Some devices restrict DownloadManager queries. */ }
        return null;
    }
    public static Translator prepare(Context context,String language,Progress progress)throws Exception {
        return prepare(context,language,TranslateLanguage.ENGLISH,progress);
    }
    public static Translator prepare(Context context,String source,String target,Progress progress)throws Exception {
        Translator client=Translation.getClient(new TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build());
        TaskLease lifetime=new TaskLease(null,client::close);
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
                if(OfflinePacks.ready(context))OfflinePacks.invalidate(context);
                ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkCapabilities network=cm==null?null:cm.getNetworkCapabilities(cm.getActiveNetwork());
                if(network==null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))throw new IllegalStateException("Models for "+pair+" are not installed. Connect once to download them, then use offline.");
                progress.show("Downloading the "+pair+" language pack for on-device translation…");
                Task<Void> preparation=downloads.joinOrStart(source,target,lifetime,
                    ()->PackDownloadRecovery.start(()->client.downloadModelIfNeeded(new DownloadConditions.Builder().build())));
                awaitPack(preparation,pair,progress,12_000L,45_000L,300_000L,late->pausedPack(context,source,target,late));
            }else progress.show("Translating "+pair+" on this device...");
            success=true;return client;
        }finally{
            // On success the caller takes ownership of its own translator.
            if(!success)lifetime.close();
        }
    }
    public static String failure(String stage,Throwable e) {
        Throwable cause=e;
        for(int i=0;i<8 && cause.getCause()!=null;i++)cause=cause.getCause();
        String message=cause.getMessage();
        if("No existing model file".equalsIgnoreCase(message))
            return "The language pack could not be downloaded. Check Wi-Fi, VPN or DNS settings, then retry in Language packs.";
        if(cause instanceof java.util.concurrent.TimeoutException)message="Taking too long. Check the connection if a model is downloading, then retry.";
        if(message==null || message.trim().isEmpty())message=cause.getClass().getSimpleName();
        if(message.length()>240)message=message.substring(0,240);
        return stage+": "+message;
    }
}
