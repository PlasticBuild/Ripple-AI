package com.plasticbuild.ripple

import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class IdleMaintenanceGuardTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun screen(interactive: Boolean) = Shadows.shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(interactive)
    private fun broadcast(action: String) {
        app.sendBroadcast(Intent(action))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    @Before fun asleep() { screen(false) }

    @Test fun stopPreventsColdStartMaintenanceUntilTheUserResumesLocalAi() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        assertTrue(IdleMaintenanceGuard.automaticAiAllowed(app))
        prefs.edit().putBoolean("local_ai_stopped", true).commit()
        try {
            assertFalse(IdleMaintenanceGuard.automaticAiAllowed(app))
            assertFalse(SnapshotAnalysisEngine.eligible(app))
            assertFalse(ChatHistoryOptimizer.eligible(app))
            assertTrue(prefs.getBoolean("local_ai_stopped", false))
        } finally { prefs.edit().remove("local_ai_stopped").commit() }
        assertTrue(IdleMaintenanceGuard.automaticAiAllowed(app))
    }

    @Test fun awakeScreenRejectsMaintenanceEvenWhenCharging() {
        assertTrue(IdleMaintenanceGuard.screenIdle(app))
        screen(true)
        assertFalse(IdleMaintenanceGuard.screenIdle(app))
        val owner = Job()
        IdleMaintenanceGuard(app, owner).use { assertTrue(owner.isCancelled) }
    }

    @Test fun wakingScreenCancelsTheNativeContinuationChildImmediately() {
        val owner = Job()
        var nativeCancellationCalled = false
        val pending = CoroutineScope(owner + Dispatchers.Unconfined).launch {
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { nativeCancellationCalled = true }
            }
        }
        IdleMaintenanceGuard(app, owner).use {
            assertTrue(pending.isActive)
            screen(true)
            broadcast(Intent.ACTION_SCREEN_ON)
            assertTrue(owner.isCancelled)
            assertTrue(nativeCancellationCalled)
            assertTrue(pending.isCompleted)
        }
    }

    @Test fun unpluggingOrUnlockingAlsoYields() {
        for (action in listOf(Intent.ACTION_POWER_DISCONNECTED, Intent.ACTION_USER_PRESENT)) {
            val owner = Job()
            IdleMaintenanceGuard(app, owner).use {
                broadcast(action)
                assertTrue(action, owner.isCancelled)
            }
        }
    }

    @Test fun ScreenOffDoesNotCancelEligibleWork() {
        val owner = Job()
        IdleMaintenanceGuard(app, owner).use {
            broadcast(Intent.ACTION_SCREEN_OFF)
            assertTrue(owner.isActive)
        }
        owner.cancel()
    }

    @Test fun ClosedGuardCannotCancelALaterRequest() {
        val oldOwner = Job()
        val oldGuard = IdleMaintenanceGuard(app, oldOwner)
        oldGuard.close()
        oldGuard.close()
        val newOwner = Job()
        IdleMaintenanceGuard(app, newOwner).use {
            broadcast(Intent.ACTION_SCREEN_ON)
            assertTrue(newOwner.isCancelled)
            assertTrue(oldOwner.isActive)
        }
        oldOwner.cancel()
    }
}
