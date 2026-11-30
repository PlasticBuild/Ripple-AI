package com.plasticbuild.ripple

import android.webkit.WebViewClient
import org.junit.Assert.*
import org.junit.Test

class BrowserAdBlockRecoveryTest {
    private val page = "https://example.org/page"
    @Test fun disabledAutomaticRetryNeverBypassesEvenAfterBlocking() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page); policy.resourceBlocked()
        assertNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT, enabled = false))
        assertTrue(policy.shouldBlock())
        assertNotNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT, enabled = true))
    }
    @Test fun unblockedFailureNeverRetries() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page)
        assertNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT)); assertTrue(policy.shouldBlock())
    }
    @Test fun failureAfterBlockingCanClaimOnlyOneTemporaryRetry() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page); policy.resourceBlocked()
        val retry = requireNotNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT))
        assertTrue(policy.claim(retry)); assertFalse(policy.shouldBlock())
        policy.observe(page)
        assertFalse(policy.shouldBlock()); assertFalse(policy.claim(retry))
        assertNull(policy.failed(page, WebViewClient.ERROR_CONNECT))
    }
    @Test fun sslAuthenticationAndUnsafeProtocolFailuresNeverRetry() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page); policy.resourceBlocked()
        listOf(WebViewClient.ERROR_FAILED_SSL_HANDSHAKE, WebViewClient.ERROR_AUTHENTICATION,
            WebViewClient.ERROR_UNSUPPORTED_SCHEME, WebViewClient.ERROR_UNSAFE_RESOURCE).forEach {
            assertNull(policy.failed(page, it))
        }
        assertTrue(policy.shouldBlock())
    }
    @Test fun newNavigationRestoresProtectionAndRejectsQueuedOldRetry() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page); policy.resourceBlocked()
        val retry = requireNotNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT))
        policy.begin("https://example.org/new")
        assertFalse(policy.claim(retry)); assertTrue(policy.shouldBlock())
        assertNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT))
    }
    @Test fun userReloadOfSamePageStartsAProtectedFreshAttempt() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page); policy.resourceBlocked()
        assertTrue(policy.claim(requireNotNull(policy.failed(page, WebViewClient.ERROR_IO))))
        policy.begin(page)
        assertTrue(policy.shouldBlock()); assertNull(policy.failed(page, WebViewClient.ERROR_IO))
    }
    @Test fun redirectCannotConsumeAnEarlierDocumentsBlockedCountOrRetry() {
        val policy = BrowserAdBlockRecovery(); policy.begin(page); policy.resourceBlocked()
        val retry = requireNotNull(policy.failed(page, WebViewClient.ERROR_TIMEOUT))
        policy.observe("https://example.org/redirected")
        assertFalse(policy.claim(retry)); assertNull(policy.failed("https://example.org/redirected", WebViewClient.ERROR_TIMEOUT))
    }
}
