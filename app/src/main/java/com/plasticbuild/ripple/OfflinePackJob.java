package com.plasticbuild.ripple;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

/** One persistent setup job; the pack manager still requires actual Wi-Fi. */
public final class OfflinePackJob extends JobService implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final int JOB_ID = 0x43545024;
    private SharedPreferences preferences;
    private JobParameters active;

    public static void ensure(Context context) {
        Context app = context.getApplicationContext();
        if (OfflinePacks.ready(app)) return;
        try {
            JobScheduler scheduler = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            NetworkRequest wifi = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                // Match JobInfo's built-in network types: Wi-Fi routed through
                // the user's VPN is still eligible for private model downloads.
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
            JobInfo existing = scheduler.getPendingJob(JOB_ID);
            // Replace older broad UNMETERED jobs once; otherwise opening the app
            // must not reset Android's setup backoff or schedule another worker.
            if (existing != null && wifi.equals(existing.getRequiredNetwork())
                && existing.isRequireBatteryNotLow() && existing.isRequireCharging()) return;
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(app, OfflinePackJob.class))
                .setRequiredNetwork(wifi)
                // The complete library is large. TranslationEngine still fetches an
                // individual requested pair immediately, independent of this job.
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .setPersisted(true)
                .setBackoffCriteria(300000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
            scheduler.schedule(job);
        } catch (RuntimeException error) {
            android.util.Log.w("CircleOfflinePacks", "Couldn't schedule model setup; it can resume when settings reopen.", error);
        }
    }

    public boolean onStartJob(JobParameters parameters) {
        if (OfflinePacks.ready(this)) return false;
        detach();
        active = parameters;
        preferences = OfflinePacks.preferences(this);
        preferences.registerOnSharedPreferenceChangeListener(this);
        OfflinePacks.start(this);
        if (OfflinePacks.ready(this)) { detach(); return false; }
        return true;
    }

    public void onSharedPreferenceChanged(SharedPreferences changed, String key) {
        if (active == null) return;
        boolean ready = OfflinePacks.ready(this), failed = OfflinePacks.failed(this);
        if (!ready && !failed) return;
        JobParameters parameters = active;
        detach();
        jobFinished(parameters, !ready);
    }

    public boolean onStopJob(JobParameters parameters) {
        detach();
        OfflinePacks.pause();
        return !OfflinePacks.ready(this);
    }

    private void detach() {
        if (preferences != null) preferences.unregisterOnSharedPreferenceChangeListener(this);
        preferences = null;
        active = null;
    }

    public void onDestroy() {
        boolean working = active != null;
        detach();
        if (working) OfflinePacks.pause();
        super.onDestroy();
    }
}
