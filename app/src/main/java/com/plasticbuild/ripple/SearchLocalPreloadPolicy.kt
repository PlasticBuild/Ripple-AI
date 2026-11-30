package com.plasticbuild.ripple

import android.os.PowerManager

/** Unseen AI is optional; leave headroom for the visible browser and keyboard. */
internal object SearchLocalPreloadPolicy {
    fun permits(resources: LocalDeviceResources): Boolean = resources.interactive &&
        !resources.lowMemory && !resources.powerSave &&
        resources.thermalStatus < PowerManager.THERMAL_STATUS_MODERATE &&
        (resources.availableBytes ?: 0L) >= 2L * 1024 * 1024 * 1024 &&
        (resources.charging || (resources.batteryPercent ?: 0) > 20)
}
