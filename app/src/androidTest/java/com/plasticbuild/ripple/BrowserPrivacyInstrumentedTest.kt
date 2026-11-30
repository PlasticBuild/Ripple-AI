package com.plasticbuild.ripple

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import android.os.SystemClock
import org.junit.runner.RunWith
import java.util.UUID

/** Synthetic cookie names only; no navigation, account, network request or global cookie clearing. */
@RunWith(AndroidJUnit4::class)
class BrowserPrivacyInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private var priorCookieChoice: Boolean? = null
    @Before fun enableSyntheticCookieFixtures() {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        priorCookieChoice = if (prefs.contains(BrowserPrivacySettings.COOKIES_KEY)) prefs.getBoolean(BrowserPrivacySettings.COOKIES_KEY, false) else null
        main { BrowserPrivacySettings.setAcceptFirstPartyCookies(context, true) }
    }
    @After fun restoreExactCookiePreference() {
        val edit = context.getSharedPreferences("circle_custom", 0).edit()
        val before = priorCookieChoice
        if (before == null) edit.remove(BrowserPrivacySettings.COOKIES_KEY) else edit.putBoolean(BrowserPrivacySettings.COOKIES_KEY, before)
        edit.commit()
        main { BrowserPrivacy.applyCookiePreferences(context) }
    }
    private fun awaitCondition(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            var okay = false; main { okay = predicate() }
            if (okay) return
            SystemClock.sleep(25)
        }
        main { assertTrue("Asynchronous profile cookie operation completed", predicate()) }
    }

    @Test fun ghostCookieJarIsSeparateClearedOnCloseAndCannotEraseOrdinarySignIn() {
        val site = "https://ripple-${UUID.randomUUID()}.invalid/"
        val token = BrowserPrivacy.openGhostSession()
        var ordinary: WebView? = null; var ghost: WebView? = null
        var normalCookies: CookieManager? = null
        var privateCookies: CookieManager? = null
        var supported = false
        try {
            main {
                ordinary = WebView(context).also { BrowserPrivacy.attach(it, null) {}; GuardClient.configure(it) }
                normalCookies = BrowserPrivacy.cookies(ordinary!!)
                normalCookies!!.setCookie(site, "ripple_normal=retained; Path=/; Secure")
                val privateView = WebView(context); ghost = privateView
                supported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                val attached = BrowserPrivacy.attach(privateView, token) {
                    BrowserPrivacy.release(privateView); privateView.stopLoading(); privateView.destroy(); ghost = null
                }
                assertEquals(supported, attached)
                assertNull(privateView.url)
                if (attached) {
                    GuardClient.configure(privateView)
                    privateCookies = BrowserPrivacy.cookies(privateView)
                    assertFalse(privateCookies!!.getCookie(site).orEmpty().contains("ripple_normal="))
                    privateCookies!!.setCookie(site, "ripple_private=discard; Path=/; Secure")
                } else { privateView.destroy(); ghost = null }
            }
            instrumentation.waitForIdleSync()
            main {
                assertTrue(normalCookies!!.getCookie(site).orEmpty().contains("ripple_normal=retained"))
                assertFalse(normalCookies!!.getCookie(site).orEmpty().contains("ripple_private="))
                if (supported) assertTrue(privateCookies!!.getCookie(site).orEmpty().contains("ripple_private=discard"))
                BrowserPrivacy.closeGhostSession(token)
                assertFalse(BrowserPrivacy.isSessionActive(token))
            }
            instrumentation.waitForIdleSync()
            if (supported) awaitCondition { !runCatching { privateCookies!!.getCookie(site) }.getOrNull().orEmpty().contains("ripple_private=") }
            main {
                // A deleted Profile may invalidate its manager. Otherwise its cookies must be empty.
                if (supported) assertFalse(runCatching { privateCookies!!.getCookie(site) }.getOrNull().orEmpty().contains("ripple_private="))
                assertTrue(normalCookies!!.getCookie(site).orEmpty().contains("ripple_normal=retained"))
                assertNull(ghost)
            }
        } finally {
            main {
                BrowserPrivacy.closeGhostSession(token)
                ghost?.let { BrowserPrivacy.release(it); it.destroy() }
                ordinary?.let { BrowserPrivacy.release(it); it.destroy() }
                normalCookies?.setCookie(site, "ripple_normal=; Path=/; Max-Age=0; Secure")
            }
        }
    }

    @Test fun ordinaryAndPrivatePopupViewsRejectThirdPartyCookies() {
        val token = BrowserPrivacy.openGhostSession()
        val views = mutableListOf<WebView>()
        try {
            main {
                repeat(2) {
                    val view = WebView(context); views += view
                    assertTrue(BrowserPrivacy.attach(view, null) {})
                    GuardClient.configure(view)
                    assertFalse(BrowserPrivacy.cookies(view).acceptThirdPartyCookies(view))
                    assertTrue(BrowserPrivacy.cookies(view).acceptCookie())
                }
                repeat(2) {
                    val view = WebView(context); views += view
                    if (BrowserPrivacy.attach(view, token) {}) {
                        GuardClient.configure(view)
                        assertFalse(BrowserPrivacy.cookies(view).acceptThirdPartyCookies(view))
                    } else assertNull(view.url) // Unsupported providers fail closed, never a shared jar.
                }
            }
        } finally { main { views.forEach { BrowserPrivacy.release(it); it.destroy() }; BrowserPrivacy.closeGhostSession(token) } }
    }

    @Test fun nextGhostChatHasAnEmptyJarAndOldCapabilityCannotReopen() {
        val oldToken = BrowserPrivacy.openGhostSession(); val nextToken = BrowserPrivacy.openGhostSession()
        val site = "https://ripple-${UUID.randomUUID()}.invalid/"
        val views = mutableListOf<WebView>()
        try {
            main {
                val old = WebView(context); views += old
                if (BrowserPrivacy.attach(old, oldToken) {}) {
                    GuardClient.configure(old); BrowserPrivacy.cookies(old).setCookie(site, "ripple_old=private; Secure; Path=/")
                }
                BrowserPrivacy.release(old); old.destroy(); views.remove(old)
                BrowserPrivacy.closeGhostSession(oldToken)
                val stale = WebView(context); views += stale
                assertFalse(BrowserPrivacy.attach(stale, oldToken) {})
                assertNull(stale.url)
                val next = WebView(context); views += next
                if (BrowserPrivacy.attach(next, nextToken) {}) {
                    GuardClient.configure(next)
                    assertFalse(BrowserPrivacy.cookies(next).getCookie(site).orEmpty().contains("ripple_old="))
                } else assertNull(next.url)
            }
        } finally { main { views.forEach { BrowserPrivacy.release(it); it.destroy() }; BrowserPrivacy.closeGhostSession(oldToken); BrowserPrivacy.closeGhostSession(nextToken) } }
    }

    @Test fun ordinaryChatsKeepTheirOwnFirstPartyCookiesAcrossOwnerCloseWithoutSharing() {
        val keyA = "synthetic-chat-a-${UUID.randomUUID()}"; val keyB = "synthetic-chat-b-${UUID.randomUUID()}"
        val site = "https://ripple-${UUID.randomUUID()}.invalid/"
        val tokens = mutableListOf<String>(); val views = mutableListOf<WebView>()
        try {
            main {
                fun create(key: String): WebView? {
                    val token = BrowserPrivacy.openChatSession(key); tokens += token
                    val view = WebView(context); views += view
                    if (!BrowserPrivacy.attach(view, token) {}) { assertNull(view.url); return null }
                    GuardClient.configure(view); return view
                }
                val a = create(keyA)
                if (a == null) {
                    assertFalse(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)); return@main
                }
                BrowserPrivacy.cookies(a).setCookie(site, "ripple_signin=chat_a; Path=/; Secure")
                val b = requireNotNull(create(keyB))
                assertFalse(BrowserPrivacy.cookies(b).getCookie(site).orEmpty().contains("ripple_signin="))
                BrowserPrivacy.release(a); a.destroy(); views.remove(a)
                // Wrong close name must still obey immutable kind and retain ordinary data.
                BrowserPrivacy.closeGhostSession(tokens.first())
                val restored = requireNotNull(create(keyA))
                assertTrue(BrowserPrivacy.cookies(restored).getCookie(site).orEmpty().contains("ripple_signin=chat_a"))
                assertFalse(BrowserPrivacy.cookies(restored).acceptThirdPartyCookies(restored))
                assertFalse(BrowserPrivacy.isSessionActive(tokens.first()))
            }
        } finally { main {
            views.forEach { BrowserPrivacy.release(it); it.destroy() }; tokens.forEach(BrowserPrivacy::closeChatSession)
            BrowserPrivacy.deleteChatProfile(keyA, context); BrowserPrivacy.deleteChatProfile(keyB, context)
        } }
    }

    @Test fun deletingOneOrdinaryChatClearsOnlyItsJar() {
        val keyA = "synthetic-delete-a-${UUID.randomUUID()}"; val keyB = "synthetic-delete-b-${UUID.randomUUID()}"
        val site = "https://ripple-${UUID.randomUUID()}.invalid/"
        val tokens = mutableListOf<String>(); val views = mutableListOf<WebView>()
        var aCookies: CookieManager? = null; var bCookies: CookieManager? = null
        try {
            main {
                listOf(keyA, keyB).forEachIndexed { index, key ->
                    val token = BrowserPrivacy.openChatSession(key); tokens += token
                    val view = WebView(context); views += view
                    if (BrowserPrivacy.attach(view, token) { BrowserPrivacy.release(view); view.destroy(); views.remove(view) }) {
                        GuardClient.configure(view)
                        val cookies = BrowserPrivacy.cookies(view)
                        cookies.setCookie(site, "ripple_owned=chat_$index; Path=/; Secure")
                        if (index == 0) aCookies = cookies else bCookies = cookies
                    }
                }
                BrowserPrivacy.deleteChatProfile(keyA, context)
                assertFalse(BrowserPrivacy.isSessionActive(tokens[0]))
                assertTrue(BrowserPrivacy.isSessionActive(tokens[1]))
            }
            instrumentation.waitForIdleSync()
            if (aCookies != null) awaitCondition { !runCatching { aCookies?.getCookie(site) }.getOrNull().orEmpty().contains("ripple_owned=") }
            main {
                assertFalse(runCatching { aCookies?.getCookie(site) }.getOrNull().orEmpty().contains("ripple_owned="))
                if (bCookies != null) assertTrue(bCookies!!.getCookie(site).orEmpty().contains("ripple_owned=chat_1"))
            }
        } finally { main {
            views.toList().forEach { BrowserPrivacy.release(it); it.destroy() }; tokens.forEach(BrowserPrivacy::closeChatSession)
            BrowserPrivacy.deleteChatProfile(keyA, context); BrowserPrivacy.deleteChatProfile(keyB, context)
        } }
    }

    @Test fun disablingCookieSavingImmediatelyBlocksActiveAndReopenedViewsWithoutDeletingTheChatJar() {
        val key = "synthetic-cookie-policy-${UUID.randomUUID()}"
        val token = BrowserPrivacy.openChatSession(key)
        val site = "https://ripple-${UUID.randomUUID()}.invalid/"
        val views = mutableListOf<WebView>()
        try {
            main {
                val view = WebView(context); views += view
                if (!BrowserPrivacy.attach(view, token) {}) {
                    assertNull(view.url); assertFalse(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)); return@main
                }
                GuardClient.configure(view)
                val cookies = BrowserPrivacy.cookies(view)
                cookies.setCookie(site, "ripple_saved=retained; Path=/; Secure")
                BrowserPrivacySettings.setAcceptFirstPartyCookies(context, false)
                assertFalse(cookies.acceptCookie()); assertFalse(cookies.acceptThirdPartyCookies(view))
                assertTrue(cookies.getCookie(site).orEmpty().contains("ripple_saved=retained"))
                val next = WebView(context); views += next
                assertTrue(BrowserPrivacy.attach(next, token) {})
                GuardClient.configure(next)
                assertFalse(BrowserPrivacy.cookies(next).acceptCookie())
                assertNull(next.url) // Policy is in place before the first possible navigation.
                BrowserPrivacySettings.setAcceptFirstPartyCookies(context, true)
                assertTrue(cookies.acceptCookie()); assertTrue(BrowserPrivacy.cookies(next).acceptCookie())
                assertFalse(cookies.acceptThirdPartyCookies(view)); assertFalse(cookies.acceptThirdPartyCookies(next))
                assertTrue(cookies.getCookie(site).orEmpty().contains("ripple_saved=retained"))
            }
        } finally { main {
            views.forEach { BrowserPrivacy.release(it); it.destroy() }
            BrowserPrivacy.closeChatSession(token); BrowserPrivacy.deleteChatProfile(key, context)
        } }
    }

}
