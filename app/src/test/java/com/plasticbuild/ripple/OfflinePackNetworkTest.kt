package com.plasticbuild.ripple

import android.app.job.JobInfo
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import com.google.android.gms.tasks.TaskCompletionSource
import org.robolectric.util.ReflectionHelpers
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
        assertTrue(job.isRequireCharging)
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
        assertTrue(upgraded.isRequireCharging)
        assertTrue(upgraded.isRequireBatteryNotLow)
    }

    @Test fun aMissingLanguageQueuesBulkRepairWithoutStartingAnUnpluggedWorker() {
        OfflinePacks.invalidate(app)
        assertTrue(scheduler.allPendingJobs.single().isRequireCharging)
        assertFalse(org.robolectric.util.ReflectionHelpers.getStaticField<Boolean>(OfflinePacks::class.java, "running"))
    }

    @Test fun completedSetupDoesNotScheduleMoreBackgroundWork() {
        app.getSharedPreferences("circle_offline_packs", 0).edit().putBoolean("complete", true).commit()
        repeat(3) { OfflinePackJob.ensure(app) }
        assertTrue(scheduler.allPendingJobs.isEmpty())
    }

    @Test fun delayedDownloadStatusDoesNotUnlockTheActionOrOverwriteNewWork() {
        val task = TaskCompletionSource<Void>()
        val type = LanguagePacks::class.java
        try {
            ReflectionHelpers.setStaticField(type, "activeTag", "es")
            ReflectionHelpers.setStaticField(type, "activeAction", "Downloading")
            LanguagePacks.reportDelayed(app, "fr", task.task)
            assertEquals("Downloading", LanguagePacks.action("es"))
            LanguagePacks.reportDelayed(app, "es", task.task)
            assertTrue(LanguagePacks.action("es").contains("Wi-Fi"))
            assertTrue(LanguagePacks.busy())
            task.setResult(null)
            ReflectionHelpers.setStaticField(type, "activeAction", "New operation")
            LanguagePacks.reportDelayed(app, "es", task.task)
            assertEquals("New operation", LanguagePacks.action("es"))
        } finally {
            ReflectionHelpers.setStaticField(type, "activeAction", null)
            ReflectionHelpers.setStaticField(type, "activeTag", null)
        }
    }

    @Test fun verifiedLateDownloadClearsOnlyItsOwnStaleError() {
        val prefs = OfflinePacks.preferences(app)
        val failure = java.util.concurrent.ExecutionException(java.io.IOException("No existing model file"))
        val description = LanguagePacks.message(failure)
        assertTrue(description.contains("Wi-Fi"))
        assertFalse(description.contains("model file"))
        prefs.edit().putStringSet("requested_models", setOf("es", "tr"))
            .putString("pack_error_es", description).putString("pack_error_tr", description)
            .putString("pack_error_de", "Could not delete").commit()
        OfflinePacks.setUserRemoved(app, "tr", true)
        LanguagePacks.reconcileDownloaded(app, setOf("es", "de"))
        assertEquals("", LanguagePacks.error(app, "es"))
        assertEquals(description, LanguagePacks.error(app, "tr"))
        assertEquals("Could not delete", LanguagePacks.error(app, "de"))
        assertTrue(OfflinePacks.isUserRemoved(app, "tr"))
        assertEquals(setOf("tr"), prefs.getStringSet("requested_models", emptySet()))
    }

    @Test fun partialLibraryOffersOnlyDownloadsForMissingLanguages() {
        val settings = OfflinePackSettings(app, false)
        val toggle = (0 until settings.childCount).map { settings.getChildAt(it) }
            .single { it.contentDescription == "Expand language packs" }
        assertEquals(View.VISIBLE, toggle.visibility)
        toggle.performClick()
        val inventory = (0 until settings.childCount).map { settings.getChildAt(it) }
            .filterIsInstance<LanguagePackView>().single()
        ReflectionHelpers.setField(inventory, "packs", listOf(
            LanguagePacks.Pack("tr", false), LanguagePacks.Pack("es", true)))
        fun actions(): List<String> {
            ReflectionHelpers.callInstanceMethod<Unit>(inventory, "render")
            val buttons = mutableListOf<String>()
            fun visit(view: View) {
                if (view is Button) buttons.add(view.contentDescription.toString())
                if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
            }
            visit(inventory)
            return buttons
        }
        settings.bind()
        assertEquals(View.VISIBLE, inventory.visibility)
        assertEquals(listOf("Download Turkish language pack"), actions())
        assertFalse(LanguagePacks.delete(app, "es"))
        assertFalse(LanguagePacks.redownload(app, "es"))
        assertFalse(LanguagePacks.install(app, "en"))
        assertTrue(OfflinePacks.preferences(app).all.isEmpty())
        OfflinePacks.preferences(app).edit().putBoolean("complete", true).commit()
        assertEquals(listOf("Download Turkish language pack", "Delete Spanish language pack",
            "Redownload Spanish language pack"), actions())
    }

    @Test fun languageSearchPreservesFilterAndOffersRetryOnlyForMissingFailedPacks() {
        val view = LanguagePackView(app)
        val packs = listOf(LanguagePacks.Pack("es", false), LanguagePacks.Pack("fr", false),
            LanguagePacks.Pack("zh", false))
        ReflectionHelpers.setField(view, "packs", packs)
        val prefs = OfflinePacks.preferences(app)
        prefs.edit().putString("pack_error_es", "Check Wi-Fi").commit()
        ReflectionHelpers.callInstanceMethod<Unit>(view, "render")
        val search: android.widget.EditText = ReflectionHelpers.getField(view, "filter")
        val rows: ViewGroup = ReflectionHelpers.getField(view, "rows")
        val empty: View = ReflectionHelpers.getField(view, "empty")
        fun matches() = (0 until rows.childCount).filter { rows.getChildAt(it).visibility == View.VISIBLE }
        val first = rows.getChildAt(0)
        for (query in listOf("spanish", "ES", "  ESPAÑOL ", "espanol")) {
            search.setText(query)
            assertEquals(listOf(0), matches())
        }
        assertSame(first, rows.getChildAt(0))
        val button = (first as ViewGroup).getChildAt(1) as Button
        assertEquals("Retry Spanish language pack", button.contentDescription)
        search.setText("francais")
        assertEquals(listOf(1), matches())
        search.setText("not-a-language")
        assertTrue(matches().isEmpty())
        assertEquals(View.VISIBLE, empty.visibility)
        search.setText("es")
        prefs.edit().remove("pack_error_es").commit()
        ReflectionHelpers.callInstanceMethod<Unit>(view, "render")
        assertEquals(listOf(0), matches())
        assertEquals("Download Spanish language pack", (rows.getChildAt(0) as ViewGroup).getChildAt(1).contentDescription)
        search.setText("")
        assertEquals(listOf(0,1,2), matches())
        assertEquals(View.GONE, empty.visibility)
        assertFalse(LanguagePacks.busy())
    }

    @Test fun incompleteSetupAllowsExplicitDownloadWithoutBulkSetupOrLossOfRemovalIntent() {
        offlineWifi()
        OfflinePacks.setUserRemoved(app, "tr", true)
        assertTrue(LanguagePacks.install(app, "tr"))
        awaitAction()
        assertTrue(LanguagePacks.error(app, "tr").contains("Connect to Wi-Fi"))
        assertTrue(OfflinePacks.isUserRemoved(app, "tr"))
        assertFalse(OfflinePacks.ready(app))
        assertFalse(OfflinePacks.preparing())
        assertTrue(scheduler.allPendingJobs.isEmpty())
        assertTrue(OfflinePacks.preferences(app).getStringSet("requested_models", emptySet())!!.isEmpty())
    }

    @Test fun pausedBulkSdkTaskBlocksIndividualDownloadUntilItReallyFinishes() {
        val pending = TaskCompletionSource<Void>()
        ReflectionHelpers.setStaticField(OfflinePacks::class.java, "pendingDownload", pending.task)
        try {
            assertFalse(LanguagePacks.install(app, "tr"))
            assertFalse(LanguagePacks.busy())
            pending.setResult(null)
            assertTrue(OfflinePacks.individualActionAllowed())
        } finally {
            ReflectionHelpers.setStaticField(OfflinePacks::class.java, "pendingDownload", null)
        }
    }

    @Test fun bulkJobDefersDuringExplicitDownloadAndPauseCancelsDeferredStart() {
        ReflectionHelpers.setStaticField(LanguagePacks::class.java, "activeTag", "tr")
        try {
            OfflinePacks.start(app)
            assertTrue(OfflinePacks.preparing())
            assertFalse(ReflectionHelpers.getStaticField<Boolean>(OfflinePacks::class.java, "running"))
            assertNull(ReflectionHelpers.getStaticField<Thread?>(OfflinePacks::class.java, "worker"))
        } finally {
            OfflinePacks.pause()
            ReflectionHelpers.setStaticField(LanguagePacks::class.java, "activeTag", null)
        }
        OfflinePacks.individualActionFinished(app)
        assertFalse(OfflinePacks.preparing())
        assertNull(ReflectionHelpers.getStaticField<Thread?>(OfflinePacks::class.java, "worker"))
    }

    @Test fun redownloadOnCaptiveWifiKeepsExistingPackIntentAndFailsBeforeDeletion() {
        val prefs = app.getSharedPreferences("circle_offline_packs", 0)
        prefs.edit().putBoolean("complete", true).putInt("done", 58).putInt("total", 58).commit()
        offlineWifi()
        assertTrue(LanguagePacks.redownload(app, "tr"))
        awaitAction()
        assertTrue(LanguagePacks.error(app, "tr").contains("Connect to Wi-Fi"))
        assertFalse("A working pack must not be marked removed", OfflinePacks.isUserRemoved(app, "tr"))
        assertEquals(58, prefs.getInt("done", 0))
        assertTrue(prefs.getStringSet("requested_models", emptySet())!!.isEmpty())
    }

    private fun offlineWifi() {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val connectivity = Shadows.shadowOf(manager)
        @Suppress("DEPRECATION")
        val wifi = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true)
        connectivity.setActiveNetworkInfo(wifi)
        connectivity.setNetworkCapabilities(manager.activeNetwork,
            network(NetworkCapabilities.TRANSPORT_WIFI, validated = false))
    }
    private fun awaitAction() {
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (LanguagePacks.busy() && System.nanoTime() < until) Thread.sleep(2)
        assertFalse("The invalid network must not leave an SDK download running", LanguagePacks.busy())
    }
}
