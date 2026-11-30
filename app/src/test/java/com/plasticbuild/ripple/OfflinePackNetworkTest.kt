package com.plasticbuild.ripple

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.net.NetworkCapabilities
import android.net.ConnectivityManager
import android.net.NetworkInfo
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflinePackNetworkTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val scheduler get() = app.getSystemService(JobScheduler::class.java)

    @Before fun reset() {
        app.getSharedPreferences("circle_offline_packs", 0).edit().clear().commit()
        scheduler.cancelAll()
    }

    private fun network(transport: Int, validated: Boolean = true, internet: Boolean = true): NetworkCapabilities {
        val caps = NetworkCapabilities()
        Shadows.shadowOf(caps).apply {
            addTransportType(transport)
            if (internet) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (validated) addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        return caps
    }

    @Test fun captiveWifiDoesNotStartMultiGigabyteSetup() {
        assertFalse(OfflinePacks.hasWifi(network(NetworkCapabilities.TRANSPORT_WIFI, validated = false)))
        assertFalse(OfflinePacks.hasWifi(network(NetworkCapabilities.TRANSPORT_WIFI, internet = false)))
        assertFalse(OfflinePacks.hasWifi(null as NetworkCapabilities?))
        assertTrue(OfflinePacks.hasWifi(network(NetworkCapabilities.TRANSPORT_WIFI)))
    }

    @Test fun languageSetupRemainsWifiOnlyWhileOnlineAssistantAcceptsCellular() {
        val cellular = network(NetworkCapabilities.TRANSPORT_CELLULAR)
        assertFalse(OfflinePacks.hasWifi(cellular))
        assertTrue(ProcessingSettings.internetReady(cellular))
        assertFalse(OfflinePacks.hasWifi(network(NetworkCapabilities.TRANSPORT_ETHERNET)))
    }

    @Test fun backgroundJobRequiresUsableUnmeteredWifiAndHealthyBattery() {
        OfflinePackJob.ensure(app)
        val jobs = scheduler.allPendingJobs
        assertEquals(1, jobs.size)
        val job = jobs.single()
        assertTrue(job.requiredNetwork!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(job.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertTrue(job.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertTrue(job.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertFalse("A VPN must not prevent otherwise eligible Wi-Fi setup",
            job.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        assertTrue(job.isRequireBatteryNotLow)
        assertTrue(job.isPersisted)
        assertEquals(300000L, job.initialBackoffMillis)
        repeat(3) { OfflinePackJob.ensure(app) }
        assertEquals(1, scheduler.allPendingJobs.size)
        assertSame(job, scheduler.allPendingJobs.single())
    }

    @Test fun upgradesReplaceAnOlderBroadNetworkJobWithoutAddingASecondJob() {
        val old = JobInfo.Builder(0x43545024, ComponentName(app, OfflinePackJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).build()
        scheduler.schedule(old)
        OfflinePackJob.ensure(app)
        assertEquals(1, scheduler.allPendingJobs.size)
        val upgraded = scheduler.allPendingJobs.single()
        assertNotSame(old, upgraded)
        assertTrue(upgraded.requiredNetwork!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(upgraded.isRequireBatteryNotLow)
    }

    @Test fun completedSetupDoesNotScheduleMoreBackgroundWork() {
        app.getSharedPreferences("circle_offline_packs", 0).edit().putBoolean("complete", true).commit()
        repeat(3) { OfflinePackJob.ensure(app) }
        assertTrue(scheduler.allPendingJobs.isEmpty())
    }

    @Test fun redownloadOnCaptiveWifiKeepsExistingPackIntentAndFailsBeforeDeletion() {
        val prefs = app.getSharedPreferences("circle_offline_packs", 0)
        prefs.edit().putBoolean("complete", true).putInt("done", 58).putInt("total", 58).commit()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val connectivity = Shadows.shadowOf(manager)
        @Suppress("DEPRECATION")
        val wifi = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true)
        connectivity.setActiveNetworkInfo(wifi)
        connectivity.setNetworkCapabilities(manager.activeNetwork,
            network(NetworkCapabilities.TRANSPORT_WIFI, validated = false))
        assertTrue(LanguagePacks.redownload(app, "tr"))
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (LanguagePacks.busy() && System.nanoTime() < until) Thread.sleep(2)
        assertFalse("The invalid network must not leave an SDK download running", LanguagePacks.busy())
        assertTrue(LanguagePacks.error(app, "tr").contains("Connect to Wi-Fi"))
        assertFalse("A working pack must not be marked removed", OfflinePacks.isUserRemoved(app, "tr"))
        assertEquals(58, prefs.getInt("done", 0))
        assertTrue(prefs.getStringSet("requested_models", emptySet())!!.isEmpty())
    }
}
