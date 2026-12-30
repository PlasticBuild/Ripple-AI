package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class TextTranslationLifecycleTest {
    private fun panel()=TextTranslation.Panel(RuntimeEnvironment.getApplication(),"Merhaba dünya")

    @Test fun trackingSelectionBypassesModelSetupAndStaysCopyable() {
        val tracking = "0001 0203 0456 0789 0000 12"
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val panel = TextTranslation.Panel(controller.get(), tracking)
        try {
            panel.dialog.show()
            panel.start()
            panel.worker.join(3000)
            assertFalse(panel.worker.isAlive)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(panel.busy)
            assertTrue(panel.localVerbatim)
            assertEquals(tracking, panel.searchText())
            assertTrue(panel.status.text.contains("no translation needed"))
            assertEquals(android.view.View.GONE, panel.retryButton.visibility)
            assertTrue(panel.copyButton.performClick())
            val clipboard = panel.context.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(tracking, clipboard.primaryClip!!.getItemAt(0).text.toString())
        } finally {
            panel.dialog.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun languagePackStatusAndErrorSurviveRendersAndClearOnRetry() {
        val panel=panel()
        panel.updateLocal("Downloading Spanish", false)
        panel.render()
        assertEquals("Downloading Spanish", panel.status.text.toString())
        panel.updateLocal("Waiting for Wi-Fi", true)
        panel.workerFinished(false)
        repeat(3) { panel.render() }
        assertEquals("Waiting for Wi-Fi", panel.status.text.toString())
        assertEquals(android.view.View.VISIBLE, panel.retryButton.visibility)
        panel.updateLocal("Retrying", false)
        assertFalse(panel.retryNeeded)
        assertEquals(android.view.View.GONE, panel.retryButton.visibility)
        panel.localAnswer="Translated"
        panel.render()
        assertFalse(panel.status.text.contains("Retrying"))
    }

    @Test fun returningToCompletedSelectedTextKeepsTheAnswerWithoutAnotherWorker() {
        val panel=panel()
        panel.localAnswer="Hello world";panel.translated="Hello world"
        panel.pauseWork();panel.resumeWork()
        assertEquals("Hello world",panel.localAnswer)
        assertEquals("Hello world",panel.translated)
        assertNull(panel.worker)
    }
    @Test fun hiddenSelectedTranslationInterruptsAndWaitsForPriorWorkerToFinish() {
        val panel=panel();val entered=CountDownLatch(1);val interrupted=AtomicBoolean()
        val worker=Thread {
            entered.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { interrupted.set(true) }
        }
        panel.busy=true;panel.worker=worker;worker.start()
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        panel.pauseWork();worker.join(5000);assertTrue(interrupted.get())
        panel.resumeWork();assertSame(worker,panel.worker)
        panel.closed=true;panel.workerFinished(true)
        assertFalse(panel.busy);assertSame(worker,panel.worker)
    }
    @Test fun hiddenRetryCannotStartLanguageDetection() {
        val panel=panel()
        panel.pauseWork();panel.start()
        assertTrue(panel.resumePending);assertFalse(panel.busy);assertNull(panel.worker)
        panel.closed=true;panel.resumeWork();assertNull(panel.worker)
    }

    @Test fun compareChangesOnlyTheVisibleTextAndNeverRestartsTheWorker() {
        val panel=panel()
        panel.localAnswer="Hello world"
        panel.render()
        assertEquals(android.view.View.VISIBLE, panel.compareButton.visibility)
        panel.compareButton.performClick()
        assertEquals(panel.source, panel.searchText())
        assertEquals("Original text",panel.heading.text.toString())
        android.text.Selection.setSelection(panel.result.text as android.text.Spannable,0,7)
        panel.render()
        assertEquals("Merhaba",panel.searchText())
        panel.copyButton.performClick()
        val clipboard=panel.context.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals("Merhaba",clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertEquals("Original text",clipboard.primaryClip!!.description.label)
        panel.pauseWork(); panel.compareButton.performClick()
        assertTrue(panel.showingOriginal)
        assertNull(panel.searchText())
        panel.resumeWork(); panel.compareButton.performClick()
        assertEquals("Hello world",panel.searchText())
        assertNull(panel.worker)
        panel.localAnswer=panel.source
        panel.render()
        assertEquals(android.view.View.GONE,panel.compareButton.visibility)
    }

    @Test fun copyUsesHighlightedTextAndPreservesFormattingAcrossRefresh() {
        val panel=panel()
        panel.localAnswer="Intro\nFirst row\t42\nEnd"
        panel.render()
        android.text.Selection.setSelection(panel.result.text as android.text.Spannable,18,6)
        panel.render()
        assertEquals("First row\t42",panel.searchText())
        panel.copyButton.performClick()
        val manager=panel.context.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals("First row\t42", manager.primaryClip!!.getItemAt(0).text.toString())
    }
    @Test fun pausedLockedOrClosedTranslationCannotCopyOrHandOffAStalePassage() {
        val panel=panel()
        val app=RuntimeEnvironment.getApplication()
        val clipboard=app.getSystemService(android.content.ClipboardManager::class.java)
        val keyguard=org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("synthetic", "unchanged"))
        panel.localAnswer="Synthetic paragraph"; panel.render()
        fun assertInert() {
            panel.copyButton.performClick()
            assertEquals("unchanged",clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertNull(panel.searchText())
        }
        panel.pauseWork();assertInert()
        panel.resumeWork();assertEquals(panel.localAnswer,panel.searchText())
        keyguard.setKeyguardLocked(true)
        try { assertInert() } finally { keyguard.setKeyguardLocked(false) }
        assertEquals(panel.localAnswer,panel.searchText())
        panel.closed=true;assertInert()
    }

    @Test fun collapsedSelectionCopiesAllAndSplitEmojiRemainsWhole() {
        val panel=panel()
        panel.localAnswer="a\uD83D\uDE80b"
        panel.render()
        val value=panel.result.text as android.text.Spannable
        android.text.Selection.setSelection(value,1,1)
        assertEquals(panel.localAnswer,panel.searchText())
        android.text.Selection.setSelection(value,2,3)
        assertEquals("\uD83D\uDE80",panel.searchText())
    }
    @Test fun selectedTranslationIncludesWholeCombiningSequenceOrFamilyEmoji() {
        val panel=panel()
        for(cluster in listOf("e\u0301","👨‍👩‍👧‍👦","👍🏽")) {
            panel.localAnswer="A"+cluster+"B"
            panel.render()
            val value=panel.result.text as android.text.Spannable
            android.text.Selection.setSelection(value,cluster.length+1,cluster.length)
            assertEquals(cluster,panel.searchText())
            android.text.Selection.setSelection(value,1,2)
            assertEquals(cluster,panel.searchText())
        }
    }
    @Test fun privateTranslationRequestsHiddenClipboardPreview() {
        assertTrue(TextTranslation.translationClip("private",true).description.extras!!
            .getBoolean("android.content.extra.IS_SENSITIVE"))
        assertNull(TextTranslation.translationClip("normal",false).description.extras)
    }

    @Test fun longPassageScrollsWhileActionButtonsStayReachable() {
        val panel=panel()
        panel.localAnswer="A long passage with several translated words.\n".repeat(250)
        panel.render()
        val density=panel.context.resources.displayMetrics.density
        val width=(320*density).toInt()
        val limit=(360*density).toInt()
        panel.content.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(width,android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(limit,android.view.View.MeasureSpec.AT_MOST))
        panel.content.layout(0,0,width,panel.content.measuredHeight)
        assertTrue(panel.scroll.height>0)
        assertTrue(panel.scroll.getChildAt(0).height>panel.scroll.height)
        val actions=panel.copyButton.parent as android.view.View
        assertTrue(actions.top>=panel.scroll.bottom)
        assertTrue(actions.bottom<=limit)
        assertTrue(panel.copyButton.height >= (48*density).toInt())
    }

    @Test fun deniedClipboardShowsFailureAndPreservesPreviousClip() {
        val app=RuntimeEnvironment.getApplication()
        val clipboard=app.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("test","previous"))
        val denied=object:android.content.ContextWrapper(app) {
            override fun getSystemService(name:String):Any? {
                if(name==android.content.Context.CLIPBOARD_SERVICE)throw SecurityException("Denied")
                return super.getSystemService(name)
            }
        }
        TextTranslation.copy(denied,"new translation")
        assertEquals("previous",clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertEquals("Could not copy this translation. Try again.",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString())
    }
}
