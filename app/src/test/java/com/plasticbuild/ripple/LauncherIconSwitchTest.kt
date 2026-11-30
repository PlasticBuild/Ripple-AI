package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LauncherIconSwitchTest {
    @Test fun oldAndroidEnablesTargetBeforeDisablingAnything() {
        val active = mutableSetOf(LauncherIconChoice.LIQUID)
        val operations = mutableListOf<Pair<LauncherIconChoice, Boolean>>()
        LauncherIconSwitch.apply(LauncherIconChoice.CLASSIC, false, { choice, enabled ->
            operations += choice to enabled
            if (enabled) active += choice else active -= choice
            assertTrue("At least one icon must remain at each step", active.isNotEmpty())
        }, { fail("Legacy Android cannot use batch API") })
        assertEquals(LauncherIconChoice.CLASSIC to true, operations.first())
        assertEquals(setOf(LauncherIconChoice.CLASSIC), active)
    }

    @Test fun modernAndroidChangesAllComponentsInOneBatch() {
        var batches = 0
        LauncherIconSwitch.apply(LauncherIconChoice.RINGS, true,
            { _, _ -> fail("Atomic switch must not expose intermediate states") }, { batches++ })
        assertEquals(1, batches)
    }

    @Test fun failedTargetEnableNeverDisablesTheExistingIcon() {
        val operations = mutableListOf<Pair<LauncherIconChoice, Boolean>>()
        try {
            LauncherIconSwitch.apply(LauncherIconChoice.RINGS, false, { choice, enabled ->
                operations += choice to enabled
                throw IllegalStateException("Synthetic launcher failure")
            }, { fail() })
            fail("Expected launcher failure")
        } catch (_: IllegalStateException) { }
        assertEquals(listOf(LauncherIconChoice.RINGS to true), operations)
    }

    @Test fun failureAfterTargetEnableRetainsAnAvailableIcon() {
        val active = mutableSetOf(LauncherIconChoice.LIQUID)
        try {
            LauncherIconSwitch.apply(LauncherIconChoice.RINGS, false, { choice, enabled ->
                if (!enabled) throw IllegalStateException("Synthetic disable failure")
                active += choice
            }, { fail() })
            fail("Expected launcher failure")
        } catch (_: IllegalStateException) { }
        assertTrue(active.contains(LauncherIconChoice.RINGS))
        assertTrue(active.isNotEmpty())
    }
}
