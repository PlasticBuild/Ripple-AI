package com.plasticbuild.ripple

import android.app.Activity
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebView
import com.plasticbuild.ripple.BrowserAdBlockRecovery
import com.plasticbuild.ripple.BrowserPrivacySettings
import com.plasticbuild.ripple.BrowserPrivacy
import com.plasticbuild.ripple.GuardClient
import com.plasticbuild.ripple.ThemeSupport

class WebViewActivity : Activity() {
    private var browser: WebView? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra("url")
        val uri = url?.let { android.net.Uri.parse(it) }
        if (uri?.scheme !in setOf("https", "http") || uri?.host.isNullOrBlank()) { finish(); return }
        val token = intent.getStringExtra("chat_session_id") ?: intent.getStringExtra("ghost_session_id")
        val ghost = BrowserPrivacy.isGhostSession(token)
        BrowserPrivacy.unavailableReason(token)?.let { showPrivacyError(it); return }
        val view = WebView(this)
        browser = view
        if (!BrowserPrivacy.attach(view, token) {
                releaseBrowser(); showPrivacyError(BrowserPrivacy.retirementMessage(token))
            }) {
            releaseBrowser()
            showPrivacyError(BrowserPrivacy.unavailableReason(token) ?: BrowserPrivacy.BLOCKED_MESSAGE)
            return
        }
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.builtInZoomControls = true
        view.settings.displayZoomControls = false
        GuardClient.configure(view)
        ThemeSupport.applyWebTheme(view)
        view.webViewClient = object : GuardClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame && request.hasGesture()) BrowserPrivacy.beginDocument(view, request.url.toString())
                if (token == null) return false
                if (!BrowserPrivacy.isSessionActive(token)) return true
                return ghost && request.url.scheme !in setOf("https", "http")
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                val policy = BrowserPrivacy.recoveryFor(view)
                val retry = policy?.failed(request.url.toString(), error.errorCode, BrowserPrivacySettings.automaticAdBlockRetry(this@WebViewActivity)) ?: return
                view.post {
                    if (!isFinishing && browser === view && BrowserPrivacy.isSessionActive(token) && view.url == retry.url && BrowserPrivacySettings.automaticAdBlockRetry(this@WebViewActivity) && policy.claim(retry)) {
                        android.widget.Toast.makeText(this@WebViewActivity, BrowserAdBlockRecovery.NOTICE, android.widget.Toast.LENGTH_LONG).show()
                        view.reload()
                    }
                }
            }
        }
        setContentView(view)
        BrowserPrivacy.beginDocument(view, url)
        view.loadUrl(url)
    }
    override fun onResume() { super.onResume(); browser?.let { BrowserPageTimers.setRunning(it, true) } }
    override fun onPause() { browser?.let { BrowserPageTimers.setRunning(it, false) }; super.onPause() }
    private fun showPrivacyError(message: String) {
        setContentView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(android.widget.TextView(this@WebViewActivity).apply { text = message })
            addView(android.widget.Button(this@WebViewActivity).apply {
                text = "Close page"; setOnClickListener { finish() }
            })
        })
    }
    private fun releaseBrowser() {
        val view = browser; browser = null
        view?.let { BrowserPrivacy.release(it); BrowserPageTimers.release(it); it.stopLoading(); it.destroy() }
    }
    override fun onDestroy() { releaseBrowser(); super.onDestroy() }
}
