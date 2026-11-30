package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivity
import org.robolectric.util.ReflectionHelpers
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [OfflinePdfActivityTest.ChildFinishingActivity::class])
class OfflinePdfActivityTest {
    // ShadowActivity exposes launch records but no finishActivity request history.
    // Record only that framework boundary; production cleanup/result methods run unchanged.
    @Implements(Activity::class)
    class ChildFinishingActivity : ShadowActivity() {
        @Implementation protected fun finishActivity(requestCode: Int) { finishedChildren.add(requestCode) }
    }

    @Before fun reset() { finishedChildren.clear() }
    @After fun clear() { finishedChildren.clear() }
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun state(launched: Boolean? = null) = Bundle().apply {
        putString(OfflinePdfWorkspace.EXTRA_LEASE, UUID.randomUUID().toString())
        launched?.let { putBoolean(CHILD_STATE, it) }
    }
    private fun create(saved: Bundle) = Robolectric.buildActivity(OfflinePdfActivity::class.java,
        Intent(app, OfflinePdfActivity::class.java)).create(saved)

    private fun assertNoBrowserRestart(activity: OfflinePdfActivity) {
        assertNull(shadowOf(activity).peekNextStartedActivityForResult())
        assertTrue(shadowOf(app).boundServiceConnections.isEmpty())
    }

    @Test fun restoredOwnedChildClosesOnceAndRepeatedCallbacksCannotReopenIt() {
        val controller = create(state(true))
        try {
            val activity = controller.get()
            assertEquals(listOf(130), finishedChildren)
            assertNoBrowserRestart(activity)
            shadowOf(activity).callOnActivityResult(130, Activity.RESULT_CANCELED, null)
            shadowOf(activity).callOnActivityResult(130, Activity.RESULT_OK, null)
            val afterCleanup = Bundle()
            controller.saveInstanceState(afterCleanup)
            assertFalse(afterCleanup.getBoolean(CHILD_STATE))
            assertEquals(listOf(130), finishedChildren)
        } finally { controller.destroy() }
        assertEquals(listOf(130), finishedChildren)
    }

    @Test fun falseOrLegacyMissingChildFlagNeverClosesAnUnownedBrowserChild() {
        for (flag in listOf(false, null)) {
            val controller = create(state(flag))
            try {
                assertNoBrowserRestart(controller.get())
                assertTrue(finishedChildren.isEmpty())
            } finally { controller.destroy() }
        }
        assertTrue(finishedChildren.isEmpty())
    }

    @Test fun savedActiveChildOwnershipSurvivesRecreationButNormalResultClearsIt() {
        val owner = create(state(false))
        val saved = Bundle()
        try {
            // A host test cannot start real Chrome. Seed only the already-launched
            // child receipt, then exercise actual state serialization/result handling.
            ReflectionHelpers.setField(owner.get(), "launched", true)
            owner.saveInstanceState(saved)
            assertTrue(saved.getBoolean(CHILD_STATE))
            shadowOf(owner.get()).callOnActivityResult(130, Activity.RESULT_OK, null)
            val afterResult = Bundle()
            owner.saveInstanceState(afterResult)
            assertFalse(afterResult.getBoolean(CHILD_STATE))
            assertTrue(finishedChildren.isEmpty())
        } finally { owner.destroy() }
        val restored = create(saved)
        try {
            assertEquals(listOf(130), finishedChildren)
            assertNoBrowserRestart(restored.get())
        } finally { restored.destroy() }
        assertEquals(listOf(130), finishedChildren)
    }

    companion object {
        private const val CHILD_STATE = "offline_pdf_browser_launched"
        private val finishedChildren = mutableListOf<Int>()
    }
}
