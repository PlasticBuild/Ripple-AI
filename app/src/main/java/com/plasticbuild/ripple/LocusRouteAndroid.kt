package com.plasticbuild.ripple

import android.os.Build

/** Actual Android observations only; no inferred SoC ID or developer string override. */
internal object LocusRouteAndroid {
    fun device()=LocusRoutePolicy.Device(Build.VERSION.SDK_INT,
        if(Build.VERSION.SDK_INT>=31)Build.SOC_MODEL else "",Build.SUPPORTED_ABIS.toSet())
}
