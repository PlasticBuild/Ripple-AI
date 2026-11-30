package com.plasticbuild.ripple

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalMemoryTrimPolicyTest {
    @Test fun routineBackgroundTrimKeepsOnlyAnAuthorizedReply() {
        assertEquals(LocalMemoryTrimPolicy.Action.KEEP,
            LocalMemoryTrimPolicy.action(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, true))
        assertEquals(LocalMemoryTrimPolicy.Action.RELEASE,
            LocalMemoryTrimPolicy.action(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, false))
    }

    @Test fun actualPressureAlwaysReleasesEvenWithALease() {
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) {
            for (leased in listOf(false, true)) assertEquals(LocalMemoryTrimPolicy.Action.RELEASE,
                LocalMemoryTrimPolicy.action(level, leased))
        }
    }

    @Test fun uiHiddenStillAppliesTheForegroundGate() {
        for (leased in listOf(false, true)) assertEquals(LocalMemoryTrimPolicy.Action.LEAVE_FOREGROUND,
            LocalMemoryTrimPolicy.action(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, leased))
        assertEquals(LocalMemoryTrimPolicy.Action.KEEP,
            LocalMemoryTrimPolicy.action(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, true))
    }
}
