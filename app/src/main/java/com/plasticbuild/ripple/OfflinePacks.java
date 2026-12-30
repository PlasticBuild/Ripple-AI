package com.plasticbuild.ripple;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One-time Wi-Fi preparation of every supported translation pack. */
public final class OfflinePacks {
    // Shared with LanguagePacks so the SDK bulk and explicit actions cannot both claim a download.
    static final Object LOCK=new Object();
    private static boolean deferredBulkStart;
    private static final String PREFS="circle_offline_packs";
    private static final String COMPLETE="complete", STATE="state", DONE="done", TOTAL="total", ERROR="error";
    private static final String PREPARING="preparing", WIFI="wifi", READY="ready", FAILED="failed";
    private static final int DEFAULT_TOTAL=58;
    private static final String REMOVED="user_removed_models";
    private static boolean running;
    private static boolean stopping,restartAfterStop,paused;
    private static Thread worker;
    private static ConnectivityManager connectivity;
    private static ConnectivityManager.NetworkCallback networkCallback;
    // ML Kit has no public cancellation API. Keep a timed-out task so retries do
    // not request another pack while the original download is still running.
    private static Task<Void> pendingDownload;

    private OfflinePacks() {}

    static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE);
    }

    public static boolean ready(Context context) {
        return preferences(context).getBoolean(COMPLETE,false);
    }

    public static boolean isUserRemoved(Context context,String language) {
        return preferences(context).getStringSet(REMOVED,Collections.<String>emptySet()).contains(language);
    }

    static void setUserRemoved(Context context,String language,boolean removed) {
        synchronized(LOCK) {
            if(TranslateLanguage.ENGLISH.equals(language))return;
            SharedPreferences prefs=preferences(context);
            Set<String> tags=new LinkedHashSet<>(prefs.getStringSet(REMOVED,Collections.<String>emptySet()));
            if(!(removed?tags.add(language):tags.remove(language)))return;
            SharedPreferences.Editor edit=prefs.edit().putStringSet(REMOVED,tags);
            if(prefs.getBoolean(COMPLETE,false))edit.putInt(DONE,Math.max(0,prefs.getInt(TOTAL,DEFAULT_TOTAL)-tags.size()));
            edit.apply();
        }
    }

    public static boolean failed(Context context) {
        return FAILED.equals(preferences(context).getString(STATE,PREPARING));
    }

    static boolean preparing() {
        synchronized (LOCK) { return (running || deferredBulkStart) && !paused; }
    }

    static boolean individualActionAllowed() {
        synchronized(LOCK) {
            return !running && (pendingDownload==null || pendingDownload.isComplete());
        }
    }

    static void individualActionFinished(Context app) {
        synchronized(LOCK) {
            if(!deferredBulkStart)return;
            deferredBulkStart=false;
            if(!paused)start(app);
        }
    }

    public static String status(Context context) {
        SharedPreferences prefs=preferences(context);
        int done=prefs.getInt(DONE,0),total=prefs.getInt(TOTAL,DEFAULT_TOTAL);
        if(prefs.getBoolean(COMPLETE,false))return prefs.getStringSet(REMOVED,Collections.<String>emptySet()).isEmpty()
                ? "Ready for offline translation" : done+"/"+total+" offline language packs installed";
        String state=prefs.getString(STATE,PREPARING);
        if(WIFI.equals(state))return "Waiting for Wi-Fi · "+done+"/"+total+" language packs ready";
        if(FAILED.equals(state)) {
            String error=prefs.getString(ERROR,"");
            return "Offline setup paused · "+done+"/"+total+" packs ready. Tap Retry."
                    +(error.isEmpty()?"":"\n"+error);
        }
        if(!preparing()) return "Choose languages for offline translation";
        return "Preparing "+done+"/"+total+" offline language packs";
    }

    public static void start(Context context) {
        final Context app=context.getApplicationContext();
        synchronized(LOCK) {
            if(ready(app)) { stopNetworkListenerLocked();return; }
            paused=false;
            if(LanguagePacks.busy()) {
                deferredBulkStart=true;
                // A pending job must not mistake an earlier failed state for its own failure.
                preferences(app).edit().putString(STATE,PREPARING).putString(ERROR,"").apply();
                return;
            }
            if(running) { if(stopping)restartAfterStop=true;return; }
            running=true;
            stopping=false;
            SharedPreferences prefs=preferences(app);
            update(prefs,PREPARING,prefs.getInt(DONE,0),prefs.getInt(TOTAL,DEFAULT_TOTAL),"");
            worker=new Thread(new Runnable() {
                @Override public void run() { prepare(app); }
            },"CircleOfflinePacks");
            worker.setDaemon(true);
            try { worker.start(); }
            catch(RuntimeException error) {
                running=false;
                worker=null;
                stopNetworkListenerLocked();
                fail(app,error);
            }
        }
    }

    /** Release this process's wait when Android stops the background setup job. */
    public static void pause() {
        synchronized(LOCK) {
            restartAfterStop=false;
            paused=true;
            deferredBulkStart=false;
            stopNetworkListenerLocked();
            if(running) {
                stopping=true;
                worker.interrupt();
            }
        }
    }

    public static void retry(Context context) {
        synchronized(LOCK) {
            if(ready(context))return;
            if(running) { if(stopping)start(context);return; }
            SharedPreferences prefs=preferences(context);
            update(prefs,PREPARING,prefs.getInt(DONE,0),prefs.getInt(TOTAL,DEFAULT_TOTAL),"");
            start(context);
        }
    }

    /** Called when the translator discovers a pack was removed after setup. */
    public static void invalidate(Context context) {
        preferences(context).edit().putBoolean(COMPLETE,false).putString(STATE,PREPARING)
                .putInt(DONE,0).putString(ERROR,"").apply();
        // TranslationEngine requests its missing pair now. Let JobScheduler decide
        // when the rest of the library can be replenished.
        OfflinePackJob.ensure(context);
    }

    private static void prepare(Context app) {
        boolean waitingForWifi=false;
        SharedPreferences prefs=preferences(app);
        try {
            TranslationEngine.initialize(app);
            LinkedHashSet<String> languages=new LinkedHashSet<String>();
            for(String tag:TranslateLanguage.getAllLanguages()) {
                String language=TranslateLanguage.fromLanguageTag(tag);
                if(language!=null && !TranslateLanguage.ENGLISH.equals(language))languages.add(language);
            }
            int total=languages.size(),done=0;
            if(total==0)throw new IllegalStateException("No translation languages are available.");
            checkStopped();
            update(prefs,PREPARING,0,total,"");
            ensureNetworkListener(app);
            RemoteModelManager manager=RemoteModelManager.getInstance();
            ArrayList<String> missing=new ArrayList<String>();
            // Query the SDK's installed inventory once, rather than awaiting
            // one metadata task for every supported language at each resume.
            Set<TranslateRemoteModel> downloaded=Tasks.await(
                    manager.getDownloadedModels(TranslateRemoteModel.class),20,TimeUnit.SECONDS);
            Set<String> installedLanguages=new LinkedHashSet<String>();
            for(TranslateRemoteModel model:downloaded)installedLanguages.add(model.getLanguage());
            for(String language:languages) {
                checkStopped();
                if(isUserRemoved(app,language))continue;
                if(installedLanguages.contains(language))done++;
                else missing.add(language);
            }
            update(prefs,PREPARING,done,total,"");
            Task<Void> pending;
            synchronized(LOCK) { pending=pendingDownload; }
            if(pending!=null && !missing.isEmpty()) {
                if(pending.isComplete()) {
                    synchronized(LOCK) { if(pendingDownload==pending)pendingDownload=null; }
                } else if(!hasWifi(app)) {
                    waitingForWifi=true;
                    update(prefs,WIFI,prefs.getInt(DONE,0),total,"");
                    return;
                } else awaitDownload(pending);
            }
            DownloadConditions conditions=new DownloadConditions.Builder().requireWifi().build();
            for(String language:missing) {
                checkStopped();
                if(isUserRemoved(app,language))continue;
                TranslateRemoteModel model=new TranslateRemoteModel.Builder(language).build();
                boolean installed=Tasks.await(manager.isModelDownloaded(model),20,TimeUnit.SECONDS);
                if(!installed) {
                    if(!hasWifi(app)) {
                        waitingForWifi=true;
                        update(prefs,WIFI,done,total,"");
                        return;
                    }
                    update(prefs,PREPARING,done,total,"");
                    Task<Void> download;
                    synchronized(LOCK) {
                        checkStopped();
                        download=PackDownloadRecovery.start(()->manager.download(model,conditions), () -> { synchronized(LOCK) { return !stopping && !paused; } });
                        pendingDownload=download;
                    }
                    awaitDownload(download);
                    if(!Tasks.await(manager.isModelDownloaded(model),20,TimeUnit.SECONDS))
                        throw new IllegalStateException("The "+language+" pack could not be verified. Tap Retry.");
                }
                done++;
                update(prefs,PREPARING,done,total,"");
            }
            checkStopped();
            // Commit on the worker so future launches can trust completed setup
            // without accessing the network or walking all 58 model entries.
            if(!prefs.edit().putBoolean(COMPLETE,true).putString(STATE,READY)
                    .putInt(DONE,done).putInt(TOTAL,total).putString(ERROR,"").commit()) {
                prefs.edit().putBoolean(COMPLETE,false).apply();
                throw new IllegalStateException("Could not save offline setup. Tap Retry.");
            }
        } catch(Exception error) {
            if(error instanceof InterruptedException)Thread.currentThread().interrupt();
            boolean stopped;
            synchronized(LOCK) { stopped=stopping; }
            if(stopped && error instanceof InterruptedException) {
                // A JobScheduler stop is a resumable pause, not a setup failure.
            } else if(error instanceof TimeoutException && !hasWifi(app)) {
                waitingForWifi=true;
                update(prefs,WIFI,prefs.getInt(DONE,0),prefs.getInt(TOTAL,DEFAULT_TOTAL),"");
            } else fail(app,error);
        } finally {
            boolean stopped,restart;
            synchronized(LOCK) {
                running=false;
                worker=null;
                stopped=stopping;
                restart=restartAfterStop;
                stopping=false;
                restartAfterStop=false;
                if(stopped || !waitingForWifi)stopNetworkListenerLocked();
            }
            // Covers Wi-Fi arriving between the early return and this cleanup.
            if(restart || (waitingForWifi && !stopped && hasWifi(app))) {
                synchronized(LOCK) { if(!paused)start(app); }
            }
        }
    }

    private static void checkStopped() throws InterruptedException {
        synchronized(LOCK) { if(stopping)throw new InterruptedException("Offline setup paused"); }
    }

    private static void awaitDownload(Task<Void> task) throws Exception {
        try { Tasks.await(task,300,TimeUnit.SECONDS); }
        finally {
            synchronized(LOCK) {
                if(task.isComplete() && pendingDownload==task)pendingDownload=null;
            }
        }
    }

    private static void update(SharedPreferences prefs,String state,int done,int total,String error) {
        prefs.edit().putString(STATE,state).putInt(DONE,done).putInt(TOTAL,total).putString(ERROR,error).apply();
    }

    private static void fail(Context app,Exception error) {
        String message=LanguagePacks.message(error);
        SharedPreferences prefs=preferences(app);
        update(prefs,FAILED,prefs.getInt(DONE,0),prefs.getInt(TOTAL,DEFAULT_TOTAL),message);
    }

    private static boolean hasWifi(Context app) {
        ConnectivityManager manager=(ConnectivityManager)app.getSystemService(Context.CONNECTIVITY_SERVICE);
        if(manager==null)return false;
        Network active=manager.getActiveNetwork();
        NetworkCapabilities capabilities=active==null?null:manager.getNetworkCapabilities(active);
        return hasWifi(capabilities);
    }

    /** A connected access point may still require captive-portal sign-in. */
    static boolean hasWifi(NetworkCapabilities capabilities) {
        return capabilities!=null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private static void ensureNetworkListener(final Context app) throws InterruptedException {
        synchronized(LOCK) {
            checkStopped();
            if(networkCallback!=null)return;
            ConnectivityManager manager=(ConnectivityManager)app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if(manager==null)throw new IllegalStateException("Wi-Fi status is unavailable. Tap Retry.");
            ConnectivityManager.NetworkCallback callback=new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { networkChanged(app,this); }
                @Override public void onCapabilitiesChanged(Network network,NetworkCapabilities capabilities) { networkChanged(app,this); }
                @Override public void onLost(Network network) { networkChanged(app,this); }
            };
            connectivity=manager;
            networkCallback=callback;
            try { manager.registerDefaultNetworkCallback(callback); }
            catch(RuntimeException error) { connectivity=null;networkCallback=null;throw error; }
        }
    }

    private static void networkChanged(Context app,ConnectivityManager.NetworkCallback callback) {
        synchronized(LOCK) {
            if(networkCallback!=callback || stopping || paused || ready(app))return;
            boolean wifi=hasWifi(app);
            SharedPreferences prefs=preferences(app);
            if(!wifi && (!running || pendingDownload!=null))
                update(prefs,WIFI,prefs.getInt(DONE,0),prefs.getInt(TOTAL,DEFAULT_TOTAL),"");
            else if(wifi && WIFI.equals(prefs.getString(STATE,PREPARING)))
                update(prefs,PREPARING,prefs.getInt(DONE,0),prefs.getInt(TOTAL,DEFAULT_TOTAL),"");
            if(wifi && !running)start(app);
        }
    }

    private static void stopNetworkListenerLocked() {
        if(networkCallback==null)return;
        ConnectivityManager manager=connectivity;
        ConnectivityManager.NetworkCallback callback=networkCallback;
        networkCallback=null;
        connectivity=null;
        try { manager.unregisterNetworkCallback(callback); }
        catch(RuntimeException ignored) { /* Already removed by Android. */ }
    }
}
