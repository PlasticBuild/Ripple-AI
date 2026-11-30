/* Original project: AKS-Labs. PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Maintenance only: no network, OCR, image decoding, foreground service, or continuous timer. */
class SnapshotCleanupJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work?.cancel()
        work = scope.launch {
            var retry = false
            try {
                SnapshotStore.cleanup(applicationContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                retry = true
            }
            // A disconnected shared snapshot folder must not suspend private chat retention.
            try {
                com.plasticbuild.ripple.ChatHistoryStore.cleanupRecentlyDeleted(applicationContext)
                com.plasticbuild.ripple.ChatHistoryStore.refresh(applicationContext)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { retry = true }
            // Learned-note retention is independent of gallery access and optional AI optimization.
            try {
                com.plasticbuild.ripple.UserMemoryStore.refresh(applicationContext)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { retry = true }
            withContext(Dispatchers.Main) { jobFinished(params, retry) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work = null
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val JOB_ID = 0x43545348
        private const val DAY = 24L * 60L * 60L * 1000L

        fun ensure(context: Context) {
            val app = context.applicationContext
            try {
                val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
                if (scheduler.getPendingJob(JOB_ID) != null) return
                scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, SnapshotCleanupJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                    .setRequiresBatteryNotLow(true)
                    .setPeriodic(DAY, DAY / 4)
                    // RECEIVE_BOOT_COMPLETED is already declared for offline model setup.
                    .setPersisted(true)
                    .build())
            } catch (_: RuntimeException) {
                // Save/open also perform retention cleanup if Android defers or rejects the job.
            }
        }
    }
}
