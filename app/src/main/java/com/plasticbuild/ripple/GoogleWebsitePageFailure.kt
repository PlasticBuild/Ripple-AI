package com.plasticbuild.ripple

/** Metadata-only route shared by the real WebView callback and its local integration fixture.
 * https://developer.android.com/reference/android/webkit/WebViewClient#onReceivedHttpError(android.webkit.WebView,%20android.webkit.WebResourceRequest,%20android.webkit.WebResourceResponse)
 * WebView reports HTTP errors for any resource. No response body/request data is read or replayed. */
internal class GoogleHttpFailureObserver {
    internal data class Receipt(val status: Int, val retryAfter: String?, val event: Any)
    private data class Event(val owner: Any?, val nonce: Any = Any())
    private data class Start(val owner: Any, val ambiguous: Boolean = false)
    private val events = java.util.WeakHashMap<Any, Event>()
    private val starts = LinkedHashMap<String, Start>()
    @Synchronized fun clear() { starts.clear(); events.clear() }
    private fun key(url: String?, method: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest((method + "\u0000" + url.orEmpty()).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    /** Passive start metadata only. No headers, body, URL or request object is retained. */
    @Synchronized fun requestStarted(owner: Any, documentUrl: String?, requestUrl: String?, method: String) {
        if (!GoogleWebsitePagePolicy.httpFailureApplies(documentUrl, requestUrl, false, 429)) return
        val key = key(requestUrl, method)
        val old = starts[key]
        // Native callbacks do not report successful subresource completion. Repeated
        // starts in the same document retain that ownership; crossing documents poisons
        // the key. Never evict an old in-flight key and let its response acquire a new owner.
        if (old == null && starts.size >= 512) return
        starts[key] = if (old == null) Start(owner) else if (old.owner === owner) old else Start(old.owner, ambiguous = true)
    }
    @Synchronized fun observe(response: Any, documentUrl: String?, requestUrl: String?, mainFrame: Boolean,
        status: Int, retryAfter: String?, documentOwner: Any? = null, method: String = "GET"): Receipt? {
        if (!GoogleWebsitePagePolicy.httpFailureApplies(documentUrl, requestUrl, mainFrame, status)) return null
        val existing = events[response]
        if (existing != null) return if (mainFrame || existing.owner === documentOwner)
            Receipt(status, retryAfter, existing.nonce) else null
        if (!mainFrame) {
            val start = starts[key(requestUrl, method)] ?: return null
            if (documentOwner == null || start.ambiguous || start.owner !== documentOwner) return null
        }
        val event = Event(documentOwner); events[response] = event
        return Receipt(status, retryAfter, event.nonce)
    }
}

/** App-owned bounded outcomes only; no page text, URL, cookies or browsing history. */
internal enum class GoogleWebsitePageFailure(val message: String) {
    BROWSER_UNAVAILABLE("Google's website could not open in this chat. Nothing was retried; your messages are kept."),
    ATTENTION("Google's page needs attention. Nothing was retried; your messages are kept."),
    VERIFICATION("Google is requesting verification or consent before this conversation can continue. Your messages are kept."),
    RATE_LIMITED("Google asked Ripple to wait before another request. Your draft and messages are kept; nothing was resent."),
    RESPONSE_LIMIT("Google's response exceeded the page reader's limit. Your messages are kept."),
    LANDING_PAGE("Google redirected to its landing page instead of the AI conversation. Your messages are kept."),
    UNSUPPORTED_PAGE("Google opened an unsupported page. Nothing was retried; your messages are kept."),
    READER_UNAVAILABLE("Google's page could not be read within its existing wait limit. Nothing was retried; your messages are kept."),
    SCRIPT_TIMEOUT("Google's page did not acknowledge its owned operation in time. It may have received the message; nothing was retried."),
    DELIVERY_UNCERTAIN("Google's message delivery could not be confirmed. It may have received the message; nothing was retried."),
    SEND_UNAVAILABLE("Google's Send button did not become ready within 15 seconds. Nothing was sent; your message is kept."),
    RESPONSE_UNAVAILABLE("Google's owned response could not be identified within its existing wait limit. Nothing was retried; your messages are kept.");

    fun messageFor(diagnostic: GoogleWebsiteActionDiagnostic?): String = message +
        if (this in setOf(DELIVERY_UNCERTAIN, SEND_UNAVAILABLE) && diagnostic != null) " (${diagnostic.detail})" else ""
}

internal object GoogleWebsitePagePolicy {
    /** Navigation/initial upload can temporarily leave the AI page; retain the existing reader wait. */
    fun pageFailureReady(waitedMillis: Long): Boolean = waitedMillis >= 45_000L

    /** A URL-classified verification page (/sorry, /consent, accounts/consent hosts) is
     * deterministic, unlike heuristic page states. A short dwell still absorbs legitimate
     * sign-in/consent redirect bounces; a bounce back to the ready page clears the state. */
    fun verificationFailureReady(waitedMillis: Long): Boolean = waitedMillis >= 8_000L

    fun attention(reason: String): GoogleWebsitePageFailure = when (reason) {
        "verification" -> GoogleWebsitePageFailure.VERIFICATION
        "response_limit" -> GoogleWebsitePageFailure.RESPONSE_LIMIT
        else -> GoogleWebsitePageFailure.ATTENTION
    }

    /** Classify only known paths; never expose the URL, query or account information. */
    fun unsupportedPage(url: String?): GoogleWebsitePageFailure {
        val uri = runCatching { java.net.URI(url.orEmpty()) }.getOrNull()
        if (uri?.scheme != "https" || uri.rawUserInfo != null || uri.port !in setOf(-1, 443)) return GoogleWebsitePageFailure.UNSUPPORTED_PAGE
        val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
        val path = uri.path.orEmpty()
        if (host in setOf("accounts.google.com", "consent.google.com") ||
            host in setOf("google.com", "www.google.com") &&
                listOf("/sorry", "/consent").any { path == it || path.startsWith("$it/") }) return GoogleWebsitePageFailure.VERIFICATION
        if (host in setOf("google.com", "www.google.com") && uri.path in setOf("", "/", "/webhp")) return GoogleWebsitePageFailure.LANDING_PAGE
        return GoogleWebsitePageFailure.UNSUPPORTED_PAGE
    }

    /** Retry metadata is accepted only from known secure Google origins. */
    fun retryAfterApplies(url: String?): Boolean {
        val uri = runCatching { java.net.URI(url.orEmpty()) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.rawUserInfo == null && uri.port in setOf(-1, 443) &&
            uri.host?.lowercase(java.util.Locale.ROOT) in setOf("google.com", "www.google.com", "lens.google.com", "accounts.google.com", "consent.google.com")
    }

    /** Native WebView HTTP callbacks include fetch/XHR. Observe metadata, never replace requests.
     * Subresources must match the owned page origin; unrelated publishers/frames are excluded. */
    fun httpFailureApplies(documentUrl: String?, requestUrl: String?, mainFrame: Boolean, status: Int): Boolean {
        if (status !in setOf(429, 503) || !retryAfterApplies(requestUrl)) return false
        if (mainFrame) return true
        if (!retryAfterApplies(documentUrl)) return false
        val document = runCatching { java.net.URI(documentUrl) }.getOrNull() ?: return false
        val request = runCatching { java.net.URI(requestUrl) }.getOrNull() ?: return false
        fun port(uri: java.net.URI) = if (uri.port == -1) 443 else uri.port
        return document.host.equals(request.host, true) && port(document) == port(request)
    }

    /** Read-only diagnostics may describe known Google gate pages without exposing their URL. */
    fun diagnosticPage(url: String?): Boolean = GoogleAiPage.googlePage(url) ||
        unsupportedPage(url) == GoogleWebsitePageFailure.VERIFICATION

    /** Shared read-only observation. Hidden preload widgets are not a visible user challenge. */
    val verificationScript = """
        const rippleGoogleGate=(()=>{
          const trusted=location.protocol==='https:'&&!location.username&&!location.password&&(!location.port||location.port==='443');
          const host=location.hostname,path=location.pathname;
          const google=host==='google.com'||host==='www.google.com';
          const accountsPage=trusted&&host==='accounts.google.com';
          const consentPage=trusted&&(host==='consent.google.com'||google&&(path==='/consent'||path.startsWith('/consent/')));
          const sorryPage=trusted&&google&&(path==='/sorry'||path.startsWith('/sorry/'));
          const visible=e=>{
            if(!e||!e.isConnected||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;
            for(let n=e;n&&n.nodeType===1;n=n.parentElement){const s=getComputedStyle(n);
              if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0)return false;}
            const r=e.getBoundingClientRect();return r.width>0&&r.height>0&&r.right>0&&r.bottom>0&&r.left<innerWidth&&r.top<innerHeight;
          };
          const count=selector=>{const nodes=Array.from(document.querySelectorAll(selector));
            return {matched:Math.min(32,nodes.length),visible:Math.min(32,nodes.filter(visible).length)};};
          const captcha=count('#captcha-form,iframe[src*="recaptcha"],iframe[src*="hcaptcha"]');
          const consent=count('form[action*="consent"],iframe[src*="consent.google"]');
          return {blocked:accountsPage||consentPage||sorryPage||captcha.visible>0||consent.visible>0,
            accountsPage,consentPage,sorryPage,captchaMatched:captcha.matched,captchaVisible:captcha.visible,
            consentMatched:consent.matched,consentVisible:consent.visible};
        })();
    """.trimIndent()

    /** Scope the already observed desktop composer to its explicit native Google website owner. */
    fun userAgent(engine: String, directUpload: Boolean, explicitWebsite: Boolean, original: String): String =
        DirectUploadPolicy.userAgent(engine, directUpload || explicitWebsite && engine == "Google", original)
}
