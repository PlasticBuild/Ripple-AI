package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowActivity
import org.robolectric.util.ReflectionHelpers
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [AssistantPdfJobActivityTest.ChildFinishingActivity::class])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantPdfJobActivityTest {
    @Implements(Activity::class)
    class ChildFinishingActivity : ShadowActivity() {
        @Implementation protected fun finishActivity(requestCode: Int) { finishedChildren.add(requestCode) }
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { finishedChildren.clear(); ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", null) }
    @After fun cleanup() { ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", null); finishedChildren.clear() }
    private fun ticket() = AssistantPdfJobs.Ticket("synthetic-activity", JSONObject(),
        listOf(AssistantPdfJobServer.Input("input.txt", "text/plain", "owned synthetic input".toByteArray())), {})
    private fun conversionTicket() = AssistantPdfJobs.Ticket("synthetic-activity",
        JSONObject().put("steps", JSONArray().put(JSONObject().put("tool", "convert-file"))),
        listOf(AssistantPdfJobServer.Input("input.txt", "text/plain", "owned synthetic input".toByteArray())), {})
    private fun state(launched: Boolean? = null) = Bundle().apply {
        launched?.let { putBoolean(CHILD_STATE, it) }
        putInt(REQUEST_STATE, 983041)
    }
    private fun create(saved: Bundle?) = Robolectric.buildActivity(AssistantPdfJobActivity::class.java,
        Intent(app, AssistantPdfJobActivity::class.java).putExtra(AssistantPdfJobs.EXTRA_ID, "synthetic-activity")).create(saved)
    private fun noBrowserRestart(activity: AssistantPdfJobActivity) {
        assertNull(shadowOf(activity).peekNextStartedActivityForResult())
        assertTrue(shadowOf(app).boundServiceConnections.isEmpty())
    }

    @Test fun restoredOwnedChildClosesExactGeneratedRequestOnceAndCannotRestart() {
        val work = ticket()
        ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", work)
        val controller = create(state(true))
        try {
            assertEquals(listOf(983041), finishedChildren)
            assertTrue(work.result.isCancelled)
            noBrowserRestart(controller.get())
            shadowOf(controller.get()).callOnActivityResult(983041, Activity.RESULT_OK, Intent().setData(Uri.parse(work.returnUrl)))
            val after = Bundle(); controller.saveInstanceState(after)
            assertFalse(after.getBoolean(CHILD_STATE))
            assertEquals(listOf(983041), finishedChildren)
        } finally { controller.destroy(); work.retire() }
        assertEquals(listOf(983041), finishedChildren)
    }

    @Test fun missingOrFalseChildOwnershipNeverClosesAnUnownedBrowser() {
        for (flag in listOf(false, null)) {
            val controller = create(state(flag))
            try { noBrowserRestart(controller.get()); assertTrue(finishedChildren.isEmpty()) }
            finally { controller.destroy() }
        }
    }

    @Test fun restoredMissingOrDifferentJobIdCannotCancelAnUnrelatedActiveJob() {
        val work = ticket()
        ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", work)
        for (id in listOf(null, "different-job")) {
            val intent = Intent(app, AssistantPdfJobActivity::class.java)
            id?.let { intent.putExtra(AssistantPdfJobs.EXTRA_ID, it) }
            val controller = Robolectric.buildActivity(AssistantPdfJobActivity::class.java, intent).create(state(false))
            try { assertFalse(work.result.isCompleted); noBrowserRestart(controller.get()) }
            finally { controller.destroy() }
        }
        work.retire()
    }

    @Test fun unsupportedProviderCancelsClaimWithoutLaunchingAnOrdinaryTabOrService() {
        val work = ticket()
        ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", work)
        assertNull(AssistantPdfJobActivity.supportedProvider(app))
        val controller = create(null)
        try {
            assertTrue(work.result.isCancelled)
            noBrowserRestart(controller.get())
            assertNull(shadowOf(app).nextStartedService)
            assertTrue(finishedChildren.isEmpty())
        } finally { controller.destroy(); work.retire() }
    }

    @Test fun unsupportedSingleConversionReportsUnavailableAfterClosingOwner() {
        val work = conversionTicket(); var cause: Throwable? = null
        work.result.invokeOnCompletion { cause = it }
        ReflectionHelpers.setStaticField(AssistantPdfJobs::class.java, "active", work)
        val controller = create(null)
        try {
            assertTrue(cause is AssistantPdfJobs.LocalConversionUnavailable)
            assertTrue(ReflectionHelpers.getField<Boolean>(controller.get(), "closed"))
            noBrowserRestart(controller.get())
        } finally { controller.destroy(); work.retire() }
    }

    @Test fun userBackRemainsCancellationAndCannotRequestOnlineFallback() {
        val work = conversionTicket(); var cause: Throwable? = null
        work.result.invokeOnCompletion { cause = it }
        val controller = create(state(false)).start().resume()
        try {
            // Seed an already-owned job only; dispatch the real registered Back callback.
            ReflectionHelpers.setField(controller.get(), "closed", false)
            ReflectionHelpers.setField(controller.get(), "ticket", work)
            controller.get().onBackPressedDispatcher.onBackPressed()
            assertTrue(cause is AssistantPdfJobs.Canceled)
            assertFalse(cause is AssistantPdfJobs.LocalConversionUnavailable)
            noBrowserRestart(controller.get())
        } finally { controller.destroy(); work.retire() }
    }

    @Test fun actualAuthResultContractClosesTransportBeforePublishingAndRejectsLateResult() {
        val work = ticket()
        work.pendingOutputs(listOf(AssistantPdfJobServer.Output("result.txt", "text/plain", "verified result".toByteArray())))
        val transport = AssistantPdfJobServer(work.plan, work.inputs, { throw java.io.FileNotFoundException() }, {}, {}, {})
        val port = URI(transport.entryUrl).port
        // Chrome is not launched by host tests. Seed only the already-owned
        // resources, then use the real public launcher, contract and result path.
        val controller = create(state(false)).start().resume()
        val activity = controller.get()
        try {
            ReflectionHelpers.setField(activity, "closed", false)
            ReflectionHelpers.setField(activity, "ticket", work)
            ReflectionHelpers.setField(activity, "server", transport)
            ReflectionHelpers.setField(activity, "launched", true)
            val launcher = ReflectionHelpers.getField<ActivityResultLauncher<Intent>>(activity, "browserLauncher")
            launcher.launch(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:$port/synthetic-owned-auth")))
            val request = shadowOf(activity).nextStartedActivityForResult
            assertTrue(request.requestCode > 65535)
            var closedAtPublication = false
            work.result.invokeOnCompletion {
                closedAtPublication = runCatching {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
                    false
                }.getOrDefault(true) && work.inputs.single().bytes.all { it == 0.toByte() }
            }
            shadowOf(activity).callOnActivityResult(request.requestCode, Activity.RESULT_OK, Intent().setData(Uri.parse(work.returnUrl)))
            assertTrue(work.result.isCompleted && !work.result.isCancelled)
            assertTrue(closedAtPublication)
            assertNull(ReflectionHelpers.getField<Any?>(activity, "server"))
            assertTrue(finishedChildren.isEmpty())
            shadowOf(activity).callOnActivityResult(request.requestCode, Activity.RESULT_CANCELED, null)
            assertFalse(work.result.isCancelled)
        } finally { transport.close(); controller.destroy(); work.retire() }
    }

    companion object {
        private const val CHILD_STATE = "assistant_pdf_browser_launched"
        private const val REQUEST_STATE = "assistant_pdf_browser_request"
        private val finishedChildren = mutableListOf<Int>()
    }
}
