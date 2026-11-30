package com.plasticbuild.ripple

import android.content.Context
import android.os.Looper
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.time.Duration

/** Real broker/reader ownership; controlled attachment and callback scheduling, no website/network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveWebsiteDomReaderLifecycleTest {
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try {
            withTimeout(10_000) {
                while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
                work.await()
            }
        } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    private class MountedView(context: Context) : WebView(context) {
        var capture = false
        var attached = false
        var evaluations = 0
        var lastScript: String? = null
        var pendingResult: ValueCallback<String>? = null
        val callbacks = mutableListOf<Pair<Runnable, Long>>()
        val listeners = mutableListOf<View.OnAttachStateChangeListener>()
        override fun isAttachedToWindow(): Boolean = attached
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
            evaluations++; lastScript = script; pendingResult = resultCallback
        }
        fun mount() { attached = true; listeners.toList().forEach { it.onViewAttachedToWindow(this) } }
        fun unmount() { attached = false; listeners.toList().forEach { it.onViewDetachedFromWindow(this) } }
        fun poll() {
            val next = callbacks.indexOfFirst { it.second < 90_000 }
            assertTrue("Expected one owned reader poll", next >= 0)
            callbacks.removeAt(next).first.run()
        }
    }

    private suspend fun CoroutineScope.withReader(active: () -> Boolean = { true }, documentMarker: String? = null,
        purpose: BraveWebsitePurpose = BraveWebsitePurpose.RESEARCH, permit: BackgroundResponsePermit? = null,
        retained: (() -> Boolean)? = null,
        block: suspend (BraveWebsiteBroker, BraveWebsiteBroker.Request, Deferred<Result<BraveWebsiteReply>>, MountedView, BraveWebsiteDomReader) -> Unit) {
        val broker = BraveWebsiteBroker(RuntimeEnvironment.getApplication(), false, active = active)
        val reply = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { withContext(broker.requests + (permit ?: kotlin.coroutines.EmptyCoroutineContext)) {
                BraveWebsiteRequests.request("Synthetic question", emptyList(), purpose)
            } }
        }
        // ANSWER preparation selects its catalog on IO; pending is not necessarily set by UNDISPATCHED start.
        withTimeout(5_000) { while (broker.pending == null && !reply.isCompleted) delay(1) }
        val request = requireNotNull(broker.pending)
        broker.approve(request, false)
        assertNull(request.error); assertTrue(BrowserPrivacy.isGhostSession(request.sessionId))
        val view = MountedView(RuntimeEnvironment.getApplication()).apply { capture = true }
        val reader = BraveWebsiteDomReader(view, broker, request, documentMarker = documentMarker, retainedTextPage = retained)
        try { block(broker, request, reply, view, reader) }
        finally { reader.close(); broker.cancel(request); reply.cancelAndJoin(); view.capture = false; view.destroy() }
    }

    @Test fun initialUnmountedViewWaitsThenReadsButLaterDetachCancelsAndRetires() = onMain {
        withReader { _, request, reply, view, _ ->
            repeat(3) { view.poll() }
            assertFalse(reply.isCompleted); assertEquals(0, view.evaluations)
            assertTrue(BrowserPrivacy.isSessionActive(request.sessionId))
            view.mount(); view.poll(); assertEquals(1, view.evaluations)
            view.unmount()
            assertTrue(reply.await().exceptionOrNull() is CancellationException)
            assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            assertTrue(view.callbacks.isEmpty()); assertTrue(view.listeners.isEmpty())
        }
    }

    @Test fun neverMountedViewCannotExtendOriginalNinetySecondDeadline() = onMain {
        withReader { _, request, reply, view, _ ->
            view.poll()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(90))
            view.poll()
            assertTrue(reply.await().exceptionOrNull() is IOException)
            assertEquals(0, view.evaluations); assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            assertTrue(view.callbacks.isEmpty()); assertTrue(view.listeners.isEmpty())
        }
    }

    @Test fun ownerRevocationWhileAwaitingFirstMountStillCancelsImmediately() = onMain {
        var active = true
        withReader(active = { active }) { _, request, reply, view, _ ->
            view.poll(); active = false; view.poll()
            assertTrue(reply.await().exceptionOrNull() is CancellationException)
            assertEquals(0, view.evaluations); assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            assertTrue(view.callbacks.isEmpty()); assertTrue(view.listeners.isEmpty())
        }
    }

    @Test fun closeBeforeMountRemovesEveryOwnedCallbackAndListener() = onMain {
        withReader { _, _, reply, view, reader ->
            reader.close(); reader.close()
            assertTrue(view.callbacks.isEmpty()); assertTrue(view.listeners.isEmpty())
            view.mount(); view.unmount()
            assertEquals(0, view.evaluations); assertFalse(reply.isCompleted)
        }
    }
    @Test fun defaultReaderStillEvaluatesExactOriginalScriptAndAcceptsItsExistingCompleteReply() = onMain {
        withReader { _, request, reply, view, _ ->
            view.mount(); view.poll()
            assertEquals(BraveWebsiteContract.readerScript(requireNotNull(request.prompt), request.purpose), view.lastScript)
            requireNotNull(view.pendingResult).onReceiveValue("{\"state\":\"complete\",\"text\":\"Synthetic unchanged GET reply\",\"citations\":[]}")
            assertEquals("Synthetic unchanged GET reply", reply.await().getOrThrow().text)
            assertFalse(BrowserPrivacy.isSessionActive(request.sessionId)); assertTrue(view.callbacks.isEmpty())
        }
    }

    @Test fun guardedReaderUsesTheOptionalMarkerAndRetiresARefusedDocumentThroughNormalFailure() = onMain {
        withReader(documentMarker = "synthetic-document-marker") { _, request, reply, view, _ ->
            view.mount(); view.poll()
            assertEquals(BraveWebsiteDocumentGuard.script(requireNotNull(request.prompt), request.purpose, "synthetic-document-marker"), view.lastScript)
            requireNotNull(view.pendingResult).onReceiveValue("{\"state\":\"refused\",\"reason\":\"page_origin\"}")
            assertTrue(reply.await().exceptionOrNull() is IOException)
            assertFalse(BrowserPrivacy.isSessionActive(request.sessionId)); assertTrue(view.callbacks.isEmpty())
        }
    }

    @Test fun exactApprovedAnswerCanFinishDetachedWithoutASecondEvaluationOrRequest() = onMain {
        withReader(purpose = BraveWebsitePurpose.ANSWER, permit = BackgroundResponsePermit { true }, retained = { true }) {
                broker, request, reply, view, _ ->
            view.mount(); shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, view.evaluations)
            val session = request.sessionId
            broker.hostLeftForeground(); assertTrue(broker.continueInBackground(request))
            view.unmount()
            assertFalse(reply.isCompleted); assertSame(request, broker.pending)
            requireNotNull(view.pendingResult).onReceiveValue("{\"state\":\"complete\",\"text\":\"Detached original answer\",\"citations\":[]}")
            assertEquals("Detached original answer", reply.await().getOrThrow().text)
            assertEquals(1, view.evaluations); assertFalse(BrowserPrivacy.isSessionActive(session))
        }
    }

    @Test fun detachedCallbackCannotReviveAnExpiredAcceptedPermit() = onMain {
        var allowed = true
        withReader(purpose = BraveWebsitePurpose.ANSWER, permit = BackgroundResponsePermit { allowed }, retained = { true }) {
                broker, request, reply, view, _ ->
            view.mount(); shadowOf(Looper.getMainLooper()).idle()
            val callback = requireNotNull(view.pendingResult)
            broker.hostLeftForeground(); assertTrue(broker.continueInBackground(request))
            allowed = false; view.unmount()
            assertTrue(reply.await().exceptionOrNull() is CancellationException)
            allowed = true
            callback.onReceiveValue("{\"state\":\"complete\",\"text\":\"Late rejected answer\",\"citations\":[]}")
            assertNull(broker.pending); assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            assertEquals(1, view.evaluations)
        }
    }

}
