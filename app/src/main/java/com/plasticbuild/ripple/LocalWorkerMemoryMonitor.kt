package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context

/** Reads only the service-reported local worker PID; absent or failed samples stay null. */
internal class LocalWorkerMemoryMonitor(context: Context) {
    private val manager = context.applicationContext.getSystemService(ActivityManager::class.java)

    fun sample(pid: Int?): Long? {
        if (pid == null || pid <= 0) return null
        return runCatching {
            manager?.getProcessMemoryInfo(intArrayOf(pid))?.singleOrNull()?.totalPss?.toLong()?.takeIf { it > 0 }
        }.getOrNull()
    }
}
