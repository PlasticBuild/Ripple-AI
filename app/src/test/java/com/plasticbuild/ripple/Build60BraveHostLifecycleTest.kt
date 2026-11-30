package com.plasticbuild.ripple

import android.content.Context
import android.os.Looper
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration

/** Actual LifecycleRegistry events and production broker/reader ownership.
 * These controlled mount-order regressions do not qualify Compose or the Brave website.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Build60BraveHostLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        AssistantHelpSettings.setAskBeforeOnline(app, true)
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try {
            withTimeout(10_000) {
                while (!work.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                    delay(5)
                }
                work.await()
            }
        } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    private class Window(state: Lifecycle.State = Lifecycle.State.RESUMED) : LifecycleOwner {
        val events = LifecycleRegistry(this).apply { currentState = state }
        override val lifecycle: Lifecycle get() = events
    }
    private fun mount(broker: BraveWebsiteBroker, window: Window = Window(), owner: Any? = null) =
        BraveWebsiteHostLifecycle(broker, owner, window.lifecycle).also { it.attach() }

    private fun CoroutineScope.send(broker: BraveWebsiteBroker,
                                   permit: BackgroundResponsePermit = BackgroundResponsePermit { true }) =
        async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.requests + permit) { BraveWebsiteTextSend.run {
                BraveWebsiteRequests.request("Synthetic mounted-host question", emptyList(), BraveWebsitePurpose.ANSWER)
            } }
        } }

    private suspend fun pending(broker: BraveWebsiteBroker): BraveWebsiteBroker.Request {
        withTimeout(5_000) { while (broker.pending == null) delay(1) }
        return requireNotNull(broker.pending)
    }

    @Test fun resumedReplacementIgnoresOutgoingDefaultHostsPauseStopAndDisposeBeforeAnySend() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val oldWindow = Window()
        val old = mount(broker, oldWindow)
        val visible = mount(broker)
        try {
            assertFalse(old.current); assertTrue(visible.current)
            oldWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            oldWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            old.close()
            assertFalse("Outgoing null-owner disposal must not mark its visible replacement backgrounded",
                broker.hostInBackground)
            broker.reviewNextSend()
            val result = send(broker)
            val request = pending(broker)
            assertNull(request.prompt); assertNull(request.sessionId)
            assertTrue(broker.preview(request, false).contains("Synthetic mounted-host question"))
            broker.cancel(request)
            assertTrue(result.await().exceptionOrNull() is CancellationException)
        } finally { old.close(); visible.close(); broker.clearTransient() }
    }

    @Test fun outgoingRequestAndPageDisposalCannotCancelTheSameRequestTakenOverByAVisibleReplacement() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val old = mount(broker)
        val result = send(broker)
        val request = pending(broker)
        val visible = mount(broker)
        try {
            old.requestDisposed(request); old.pageDisposed(request); old.close()
            assertSame(request, broker.pending); assertFalse(result.isCompleted)
            assertFalse(broker.hostInBackground)
            broker.approve(request, false)
            assertNull(request.error); assertNotNull(request.prompt)
            val session = requireNotNull(request.sessionId)
            broker.accept(request, BraveWebsiteReply("Visible replacement answer.", emptyList()))
            assertEquals("Visible replacement answer.", result.await().getOrThrow().text)
            assertFalse(BrowserPrivacy.isSessionActive(session))
        } finally { old.close(); visible.close(); broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun latePausedMountCannotStealAResumedHostsForegroundStateOrRenderItsPendingRequest() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val visible = mount(broker)
        val laterWindow = Window(Lifecycle.State.STARTED)
        val waiting = mount(broker, laterWindow)
        try {
            assertTrue(visible.current); assertFalse(waiting.current)
            assertFalse("Attaching a paused host must not background the resumed owner", broker.hostInBackground)
            broker.reviewNextSend()
            val result = send(broker)
            val request = pending(broker)
            assertSame(request, visible.requestForRendering)
            assertNull("The paused replacement must not create a duplicate review or page", waiting.requestForRendering)
            assertNull(request.prompt); assertNull(request.sessionId)

            laterWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            assertFalse(visible.current); assertTrue(waiting.current)
            assertNull(visible.requestForRendering); assertSame(request, waiting.requestForRendering)
            assertFalse(broker.hostInBackground)
            visible.requestDisposed(request); visible.pageDisposed(request); visible.close()
            assertSame(request, broker.pending); assertFalse(result.isCompleted)
            broker.cancel(request); assertTrue(result.await().isFailure)
        } finally { visible.close(); waiting.close(); broker.clearTransient() }
    }

    @Test fun mountingAndReplacementInvalidateOwnershipReadBeforeInitialAttachForRendering() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val initialWindow = Window()
        val initial = BraveWebsiteHostLifecycle(broker, null, initialWindow.lifecycle)
        val watched = Any()
        var invalidations = 0
        val changed: (Any) -> Unit = { invalidations++ }
        val observer = SnapshotStateObserver { callback -> callback() }
        observer.start()
        var waiting: BraveWebsiteHostLifecycle? = null
        try {
            Snapshot.sendApplyNotifications()
            observer.observeReads(watched, changed) {
                assertFalse(initial.current)
                assertNull(initial.requestForRendering)
            }
            initial.attach()
            Snapshot.sendApplyNotifications()
            assertEquals("The initially empty composition must recompose after the effect registers", 1, invalidations)
            assertTrue(initial.current)

            invalidations = 0
            observer.observeReads(watched, changed) { assertTrue(initial.current) }
            val laterWindow = Window(Lifecycle.State.STARTED)
            waiting = mount(broker, laterWindow)
            Snapshot.sendApplyNotifications()
            assertEquals("A paused mount must not change the active rendering token", 0, invalidations)
            assertTrue(initial.current); assertFalse(requireNotNull(waiting).current)

            laterWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            Snapshot.sendApplyNotifications()
            assertEquals("The outgoing composition must recompose and remove its request UI", 1, invalidations)
            assertFalse(initial.current); assertTrue(requireNotNull(waiting).current)
        } finally { observer.stop(); observer.clear(); initial.close(); waiting?.close(); broker.clearTransient() }
    }

    @Test fun activeHostsPauseBlocksEveryFreshRequestUntilItsOwnResume() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val window = Window()
        val host = mount(broker, window)
        try {
            window.events.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            assertTrue(broker.hostInBackground)
            val refused = send(broker).await().exceptionOrNull()
            assertTrue(refused is IOException)
            assertTrue(refused?.message.orEmpty().contains("Open Ripple to start"))
            assertNull(broker.pending)
            window.events.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            assertFalse(broker.hostInBackground)
            val result = send(broker)
            val request = pending(broker)
            assertNotNull(request.prompt); assertNotNull(request.sessionId)
            assertTrue(request.directTextSend)
            broker.cancel(request); assertTrue(result.await().isFailure)
        } finally { host.close(); broker.clearTransient() }
    }

    @Test fun mountingAnAlreadyPausedWindowNeverGrantsForegroundPermission() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val window = Window(Lifecycle.State.STARTED)
        val host = mount(broker, window)
        try {
            assertTrue(broker.hostInBackground)
            assertTrue(send(broker).await().exceptionOrNull() is IOException)
            assertNull(broker.pending)
            window.events.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            assertFalse(broker.hostInBackground)
            val result = send(broker)
            broker.cancel(pending(broker)); assertTrue(result.await().isFailure)
        } finally { host.close(); broker.clearTransient() }
    }

    @Test fun explicitOwnerHandoffCannotBeUndoneByTheOldDefaultHostsResumeOrDispose() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val oldWindow = Window()
        val old = mount(broker, oldWindow)
        val translationOwner = Any()
        broker.claimHost(translationOwner)
        val newWindow = Window(Lifecycle.State.STARTED)
        val claimed = mount(broker, newWindow, translationOwner)
        try {
            assertFalse(old.current); assertFalse("A STARTED claimed host waits for its actual resume", claimed.current)
            oldWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            oldWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            old.close()
            assertTrue("A covered default host cannot make the paused claimed host foregrounded", broker.hostInBackground)
            assertTrue(send(broker).await().exceptionOrNull() is IOException)
            newWindow.events.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            assertTrue("The claimed host owns its page after its actual resume", claimed.current)
            assertFalse(broker.hostInBackground)
            val result = send(broker)
            broker.cancel(pending(broker)); assertTrue(result.await().isFailure)
        } finally { old.close(); claimed.close(); broker.releaseHost(translationOwner); broker.clearTransient() }
    }

    @Test fun activePauseMayContinueItsApprovedTextButRealUnmountStillCancelsTheExistingBackgroundLease() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val window = Window()
        val host = mount(broker, window)
        val result = send(broker)
        try {
            val request = pending(broker)
            assertNotNull(request.prompt)
            val session = requireNotNull(request.sessionId)
            window.events.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            assertTrue(request.backgrounded); assertTrue(broker.current(request))
            host.close()
            assertTrue(broker.hostInBackground)
            assertTrue(result.await().exceptionOrNull() is BraveWebsiteHostPaused)
            assertFalse(BrowserPrivacy.isSessionActive(session))
            assertTrue(send(broker).await().exceptionOrNull() is IOException)
        } finally { host.close(); broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun replacedPagesLateAnswerAndDetachCannotCancelOrAnswerTheRequestOwnedByTheNewMount() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        for (detachFirst in listOf(false, true)) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val old = mount(broker)
            val result = send(broker)
            val request = pending(broker)
            val view = MountedReaderView(app)
            val reader = BraveWebsiteDomReader(view, broker, request, ownsHost = { old.current })
            view.poll()
            assertEquals(1, view.evaluations)
            val late = requireNotNull(view.resultCallback)
            val visible = mount(broker)
            try {
                if (detachFirst) view.detach()
                late.onReceiveValue(JSONObject().put("state", "complete").put("text", "Stale mounted page answer.")
                    .put("citations", JSONArray()).toString())
                assertSame(request, broker.pending); assertFalse(result.isCompleted)
                assertTrue(view.callbacks.isEmpty())
                assertTrue(view.listeners.isEmpty())
                broker.accept(request, BraveWebsiteReply("Current mounted page answer.", emptyList()))
                assertEquals("Current mounted page answer.", result.await().getOrThrow().text)
            } finally {
                reader.close(); old.close(); visible.close(); broker.clearTransient()
                result.cancelAndJoin(); view.retire()
            }
        }
    }

    private class MountedReaderView(context: Context) : WebView(context) {
        private var capture = true
        private var attached = true
        var evaluations = 0
        var resultCallback: ValueCallback<String>? = null
        val callbacks = mutableListOf<Pair<Runnable, Long>>()
        val listeners = mutableListOf<View.OnAttachStateChangeListener>()
        override fun isAttachedToWindow() = attached
        override fun getUrl(): String = AskBraveBrowser.LANDING_URL
        override fun post(action: Runnable): Boolean = if (capture) { callbacks += action to 0L; true } else super.post(action)
        override fun postDelayed(action: Runnable, delayMillis: Long): Boolean =
            if (capture) { callbacks += action to delayMillis; true } else super.postDelayed(action, delayMillis)
        override fun removeCallbacks(action: Runnable): Boolean =
            if (capture) callbacks.removeAll { it.first === action } else super.removeCallbacks(action)
        override fun addOnAttachStateChangeListener(listener: View.OnAttachStateChangeListener) {
            if (capture) listeners += listener else super.addOnAttachStateChangeListener(listener)
        }
        override fun removeOnAttachStateChangeListener(listener: View.OnAttachStateChangeListener) {
            if (capture) listeners.remove(listener) else super.removeOnAttachStateChangeListener(listener)
        }
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            evaluations++; this.resultCallback = resultCallback
        }
        fun poll() {
            val index = callbacks.indexOfFirst { it.second < 90_000 }
            assertTrue(index >= 0); callbacks.removeAt(index).first.run()
        }
        fun detach() { attached = false; listeners.toList().forEach { it.onViewDetachedFromWindow(this) } }
        fun retire() { capture = false; destroy() }
    }
}
