package com.plasticbuild.ripple.ui

import android.webkit.DownloadListener
import android.webkit.WebView
import com.plasticbuild.ripple.BrowserPrivacy
import androidx.lifecycle.Lifecycle
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Invoke the actual production listener, including callbacks a renderer may suppress on destroy.
 * Synthetic URLs only; open records requests instead of launching any Activity or network work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BrowserDownloadOwnershipTest {
    private val views = mutableListOf<WebView>()
    private val released = mutableSetOf<WebView>()
    private val opened = mutableListOf<String>()
    private var visible = true
    private var lifecycle = Lifecycle.State.RESUMED
    private var main: WebView? = null
    private var popup: WebView? = null
    private val attachment = "https://example.invalid/synthetic/file.pdf?part=1#fixture"

    private fun view() = WebView(RuntimeEnvironment.getApplication()).also { views += it }
    private fun listener(owner: WebView): DownloadListener = ownedBrowserDownloadListener(owner,
        currentOwner = { popup ?: main },
        active = { visible && lifecycle.isAtLeast(Lifecycle.State.RESUMED) },
        released = { it in released }, open = { opened += it })
    private fun deliver(callback: DownloadListener, url: String = attachment) {
        callback.onDownloadStart(url, "Synthetic test", "attachment; filename=fixture.pdf", "application/pdf", 12L)
    }
    @After fun cleanup() { views.forEach(WebView::destroy) }

    @Test fun visibleCurrentPageKeepsTheExistingHttpPolicyAndExactDestination() {
        main = view()
        val callback = listener(main!!)
        deliver(callback)
        deliver(callback, "http://example.invalid/synthetic/plain.txt")
        listOf("file:///synthetic/file.pdf", "javascript:void(0)", "about:blank",
            "blob:https://example.invalid/synthetic").forEach { deliver(callback, it) }
        assertEquals(listOf(attachment, "http://example.invalid/synthetic/plain.txt"), opened)
    }

    @Test fun lateDownloadAfterEngineSwitchOrCollapseCannotOpenAndReturnDoesNotReplay() {
        main = view()
        val callback = listener(main!!)
        // Both engine switch and collapsed results retain the view with visible=false.
        visible = false
        deliver(callback)
        deliver(callback)
        assertTrue(opened.isEmpty())
        visible = true
        assertTrue("Returning must not replay discarded callbacks", opened.isEmpty())
        deliver(callback)
        assertEquals(listOf(attachment), opened)
    }

    @Test fun pauseRejectsQueuedDownloadButNewVisibleCallbackAfterResumeStillWorks() {
        main = view()
        val callback = listener(main!!)
        lifecycle = Lifecycle.State.STARTED // ON_PAUSE has removed RESUMED ownership.
        deliver(callback)
        lifecycle = Lifecycle.State.CREATED
        deliver(callback)
        assertTrue(opened.isEmpty())
        lifecycle = Lifecycle.State.RESUMED
        assertTrue(opened.isEmpty())
        deliver(callback)
        assertEquals(listOf(attachment), opened)
    }

    @Test fun disposedOwnerRejectsCallbackEvenIfCapturedVisibilityAndOwnerAreStillStale() {
        main = view()
        val callback = listener(main!!)
        released += main!!
        // Deliberately retain main/visible/resumed: released must independently veto delivery.
        deliver(callback)
        assertTrue(opened.isEmpty())
        main = null
        deliver(callback)
        assertTrue(opened.isEmpty())
    }

    @Test fun onlyCurrentPopupCanDownloadAndItsLateCallbackIsRejectedAfterClose() {
        main = view()
        val mainCallback = listener(main!!)
        popup = view()
        val popupOwner = popup!!
        val popupCallback = listener(popupOwner)
        deliver(mainCallback)
        assertTrue("Covered main page no longer owns the active browser", opened.isEmpty())
        deliver(popupCallback)
        assertEquals(listOf(attachment), opened)
        popup = null // Test current-owner rejection even before release bookkeeping runs.
        deliver(popupCallback)
        assertEquals(listOf(attachment), opened)
        deliver(mainCallback)
        assertEquals(listOf(attachment, attachment), opened)
    }

    @Test fun supersededMainCannotLaunchEvenBeforeItsReleaseCallback() {
        main = view()
        val oldCallback = listener(main!!)
        main = view()
        val replacement = listener(main!!)
        deliver(oldCallback)
        assertTrue(opened.isEmpty())
        deliver(replacement)
        assertEquals(listOf(attachment), opened)
    }

    @Test fun normalChatDownloadCannotAutomaticallyTransferToAnExternalCookieJar() {
        main = view(); val notices = mutableListOf<String>()
        val token = BrowserPrivacy.openChatSession("synthetic-download-owner")
        try {
            val callback = ownedBrowserDownloadListener(main!!, { main }, { true }, { false },
                { opened += it }, chatSessionId = token, blocked = { notices += it })
            deliver(callback)
            assertTrue(opened.isEmpty()); assertEquals(listOf(BrowserPrivacy.DOWNLOAD_EXTERNAL_MESSAGE), notices)
            BrowserPrivacy.closeChatSession(token); deliver(callback)
            assertTrue(opened.isEmpty()); assertEquals(1, notices.size)
        } finally { BrowserPrivacy.closeChatSession(token) }
    }
    @Test fun ghostChatDownloadIsBlockedWithItsPrivacyExplanation() {
        main = view(); val notices = mutableListOf<String>(); val token = BrowserPrivacy.openGhostSession()
        try {
            val callback = ownedBrowserDownloadListener(main!!, { main }, { true }, { false },
                { opened += it }, chatSessionId = token, blocked = { notices += it })
            deliver(callback)
            assertTrue(opened.isEmpty()); assertEquals(listOf(BrowserPrivacy.EXTERNAL_MESSAGE), notices)
        } finally { BrowserPrivacy.closeGhostSession(token) }
    }

}
