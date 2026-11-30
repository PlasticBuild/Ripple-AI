package com.plasticbuild.ripple

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.IdentityHashMap
import java.util.UUID
import java.util.WeakHashMap
import java.util.Collections
import java.security.MessageDigest

internal enum class BrowserSessionKind { NORMAL_CHAT, GHOST_CHAT, GOOGLE_QUERY }
internal data class BrowserSessionProfile(val name: String, val kind: BrowserSessionKind) {
    val ghost: Boolean get() = kind == BrowserSessionKind.GHOST_CHAT
    val transient: Boolean get() = kind != BrowserSessionKind.NORMAL_CHAT
}

internal object BrowserProfileIdentity {
    const val GHOST_PREFIX = "ripple_ghost_"
    const val CHAT_PREFIX = "ripple_chat_"
    const val GOOGLE_QUERY_PREFIX = "ripple_google_query_"
    fun ordinary(storageKey: String): String {
        require(storageKey.isNotBlank() && storageKey.length <= 4096)
        val hash = MessageDigest.getInstance("SHA-256").digest(storageKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return CHAT_PREFIX + hash
    }
}

/** Process-local capabilities: retiring an owner cannot reopen it, even when its normal jar persists. */
internal class GhostBrowserSessions<V>(private val newToken: () -> String = { UUID.randomUUID().toString().replace("-", "") }) {
    private class Session<V>(val profile: BrowserSessionProfile, val views: IdentityHashMap<V, () -> Unit> = IdentityHashMap())
    private val sessions = mutableMapOf<String, Session<V>>()
    private fun create(profile: (String) -> BrowserSessionProfile): String = newToken().also { token ->
        require(token.matches(Regex("[a-f0-9]{32}")) && token !in sessions)
        sessions[token] = Session(profile(token))
    }
    @Synchronized fun open(): String = create { BrowserSessionProfile(BrowserProfileIdentity.GHOST_PREFIX + it, BrowserSessionKind.GHOST_CHAT) }
    @Synchronized fun openChat(storageKey: String): String = create { BrowserSessionProfile(BrowserProfileIdentity.ordinary(storageKey), BrowserSessionKind.NORMAL_CHAT) }
    @Synchronized fun openGoogleQuery(): String = create { BrowserSessionProfile(BrowserProfileIdentity.GOOGLE_QUERY_PREFIX + it, BrowserSessionKind.GOOGLE_QUERY) }
    @Synchronized fun profile(token: String): BrowserSessionProfile? = sessions[token]?.profile
    @Synchronized fun profileActive(name: String): Boolean = sessions.values.any { it.profile.name == name }
    @Synchronized fun active(token: String): Boolean = token in sessions
    @Synchronized fun bind(token: String, view: V, retire: () -> Unit): Boolean {
        val session = sessions[token] ?: return false
        session.views[view] = retire
        return true
    }
    @Synchronized fun release(view: V) { sessions.values.forEach { it.views.remove(view) } }
    @Synchronized fun retire(token: String): List<() -> Unit> = sessions.remove(token)?.views?.values?.toList().orEmpty()
    @Synchronized fun tokensFor(name: String): List<String> = sessions.filterValues { it.profile.name == name }.keys.toList()
}

/** WebKit 1.9 profiles keep each chat's site data separate; Ghost profiles are never reused. */
internal object BrowserPrivacy {
    const val BLOCKED_MESSAGE = "Chat browsing needs an updated Android System WebView with separate browser profiles. This page was not opened."
    const val GOOGLE_BLOCKED_MESSAGE = "Fresh Google search sessions need an updated Android System WebView with separate browser profiles. This search was not opened."
    const val GOOGLE_RETIRED_MESSAGE = "This Google search has ended. Start a new search to continue."
    const val RETIRED_MESSAGE = "This chat has ended. Close this page and open a link from the current chat."
    const val EXTERNAL_MESSAGE = "External apps use their own cookies and privacy settings. Open this link from an ordinary chat instead."
    const val DOWNLOAD_EXTERNAL_MESSAGE = "To download this file, use Open in external browser. That browser uses its own cookies; Ripple's chat cookies are not shared."
    const val COOKIES_CLEARED_MESSAGE = "Saved chat cookies were cleared. Close this page and reopen the link to continue."
    const val COOKIES_CLEARING_MESSAGE = "Chat cookies are being cleared. If clearing failed, retry Clear saved chat cookies in Settings before reopening this page."
    private val sessions = GhostBrowserSessions<WebView>()
    private val viewSessions = WeakHashMap<WebView, String>()
    private val releasedViews = Collections.newSetFromMap(WeakHashMap<WebView, Boolean>())
    private val recovery = WeakHashMap<WebView, BrowserAdBlockRecovery>()
    private val liveViews = Collections.newSetFromMap(WeakHashMap<WebView, Boolean>())
    private val knownCookies = Collections.newSetFromMap(WeakHashMap<CookieManager, Boolean>())
    private val cookieClears = BrowserCookieClearGate()
    private val retirementMessages = LinkedHashMap<String, String>()
    private val profiles = mutableMapOf<String, Profile>() // Main-thread only.
    private var swept = false
    @Volatile private var appContext: Context? = null
    private const val DELETED_PROFILES_KEY = "browser_deleted_chat_profiles"
    private const val CLEARING_PROFILES_KEY = "browser_clearing_chat_cookies"
    private const val MAX_CLEAR_PROFILES = 512
    @Volatile private var malformedClearMetadata = false
    private fun ordinaryProfileName(name: String): Boolean =
        name.startsWith(BrowserProfileIdentity.CHAT_PREFIX) &&
            name.removePrefix(BrowserProfileIdentity.CHAT_PREFIX).matches(Regex("[a-f0-9]{64}"))
    private fun pendingCookieClears(context: Context): Set<String> {
        val names = runCatching {
            context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
                .getStringSet(CLEARING_PROFILES_KEY, emptySet()).orEmpty().toSet()
        }.getOrElse { malformedClearMetadata = true; return emptySet() }
        val valid = runCatching { names.filter(::ordinaryProfileName).toSet() }
            .getOrElse { malformedClearMetadata = true; return emptySet() }
        if (valid.size != names.size) malformedClearMetadata = true
        // Do not truncate a previously stored barrier, even if it exceeds the new-action bound.
        return valid
    }
    private fun cookieClearBlocked(spec: BrowserSessionProfile): Boolean =
        spec.kind == BrowserSessionKind.NORMAL_CHAT && (malformedClearMetadata || cookieClears.blocked(spec.name))
    private fun savePendingCookieClears(context: Context, names: Set<String>): Boolean {
        if (names.size > MAX_CLEAR_PROFILES || names.any { !ordinaryProfileName(it) }) return false
        val edit = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit()
        if (names.isEmpty()) edit.remove(CLEARING_PROFILES_KEY) else edit.putStringSet(CLEARING_PROFILES_KEY, names)
        val saved = edit.commit()
        if (saved) malformedClearMetadata = false
        return saved
    }

    fun openGhostSession(): String = sessions.open()
    fun openChatSession(storageKey: String): String = sessions.openChat(storageKey)
    fun openGoogleQuerySession(): String = sessions.openGoogleQuery()
    fun isGhostSession(token: String?): Boolean = token?.let { sessions.profile(it)?.ghost } == true
    fun retirementMessage(token: String?): String = synchronized(retirementMessages) { retirementMessages[token] ?: RETIRED_MESSAGE }
    fun isSessionActive(token: String?): Boolean = token == null || sessions.active(token)
    fun unavailableReason(token: String?): String? = when {
        token == null -> null
        !sessions.active(token) -> retirementMessage(token)
        sessions.profile(token)?.let(::cookieClearBlocked) == true -> COOKIES_CLEARING_MESSAGE
        !supportsProfiles() -> if (sessions.profile(token)?.kind == BrowserSessionKind.GOOGLE_QUERY) GOOGLE_BLOCKED_MESSAGE else BLOCKED_MESSAGE
        else -> null
    }

    /** Must be the first operation on a newly constructed WebView, before settings/clients/load. */
    fun attach(view: WebView, token: String?, onRetired: () -> Unit): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        appContext = view.context.applicationContext
        cookieClears.restore(pendingCookieClears(view.context.applicationContext))
        runCatching { sweepOrphans() }
        if (token == null) return true
        val spec = sessions.profile(token) ?: return false
        if (cookieClearBlocked(spec)) return false
        val deleted = appContext?.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
            ?.getStringSet(DELETED_PROFILES_KEY, emptySet()).orEmpty()
        if (spec.kind == BrowserSessionKind.NORMAL_CHAT && spec.name in deleted) { closeChatSession(token); return false }
        if (!supportsProfiles()) return false
        return try {
            WebViewCompat.setProfile(view, spec.name)
            val profile = WebViewCompat.getProfile(view)
            profiles[token] = profile
            // Apply the current cookie policy before a retained profile's workers can resume.
            configureCookies(view)
            configureWorkers(profile, view.context.applicationContext, spec.name)
            synchronized(viewSessions) { viewSessions[view] = token }
            if (!sessions.bind(token, view, onRetired)) {
                synchronized(viewSessions) { releasedViews.add(view); viewSessions.remove(view) }
                profiles.remove(token)
                if (spec.transient) {
                    clearProfile(token, profile)
                    runCatching { ProfileStore.getInstance().deleteProfile(spec.name) }
                } else if (!sessions.profileActive(spec.name)) {
                    runCatching { profile.serviceWorkerController.serviceWorkerWebSettings.blockNetworkLoads = true }
                }
                false
            } else true
        } catch (_: RuntimeException) { false }
    }

    fun release(view: WebView) {
        sessions.release(view)
        synchronized(viewSessions) { releasedViews.add(view); viewSessions.remove(view); recovery.remove(view); liveViews.remove(view) }
    }

    /** These methods defensively dispatch by immutable kind, never by their caller-supplied name. */
    fun closeGhostSession(token: String?) = closeSession(token)
    fun closeChatSession(token: String?) = closeSession(token)
    fun closeGoogleQuerySession(token: String?) = closeSession(token)

    /** Revocation is immediate; Android profile data deletion itself can finish asynchronously. */
    private fun closeSession(token: String?) {
        if (token == null) return
        val spec = sessions.profile(token) ?: return
        if (spec.kind == BrowserSessionKind.GOOGLE_QUERY) synchronized(retirementMessages) {
            retirementMessages[token] = GOOGLE_RETIRED_MESSAGE
            if (retirementMessages.size > 64) retirementMessages.remove(retirementMessages.keys.first())
        }
        val retire = sessions.retire(token)
        onMain {
            retire.forEach { callback -> runCatching(callback) }
            val profile = profiles.remove(token)
            if (spec.transient) {
                profile?.let { clearProfile(token, it) }
                // Loaded profiles may be undeletable until the next process; they are never reused.
                if (supportsProfiles()) runCatching { ProfileStore.getInstance().deleteProfile(spec.name) }
            } else if (!sessions.profileActive(spec.name)) {
                // Preserve this chat's first-party login/storage; prevent retired background workers fetching.
                profile?.let {
                    runCatching { it.cookieManager.flush() }
                    runCatching { it.serviceWorkerController.serviceWorkerWebSettings.blockNetworkLoads = true }
                }
            }
        }
    }

    /** Called only after this exact chat was successfully deleted, never for an ordinary close. */
    fun deleteChatProfile(storageKey: String, context: Context? = null) {
        val name = BrowserProfileIdentity.ordinary(storageKey)
        val app = context?.applicationContext ?: appContext
        if (app != null) {
            appContext = app
            val prefs = app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
            synchronized(this) {
                val deleted = prefs.getStringSet(DELETED_PROFILES_KEY, emptySet()).orEmpty().toMutableSet()
                deleted.add(name)
                prefs.edit().putStringSet(DELETED_PROFILES_KEY, deleted).apply()
            }
        }
        sessions.tokensFor(name).forEach(::closeChatSession)
        onMain {
            if (!supportsProfiles()) return@onMain
            val store = runCatching { ProfileStore.getInstance() }.getOrNull() ?: return@onMain
            // If loaded this process, clear this one profile before the asynchronous deletion attempt.
            val profile = runCatching { store.getProfile(name) }.getOrNull()
            if (profile != null) {
                runCatching { profile.serviceWorkerController.serviceWorkerWebSettings.blockNetworkLoads = true }
                runCatching { profile.cookieManager.removeAllCookies(null) }
                runCatching { profile.webStorage.deleteAllData() }
                runCatching { profile.geolocationPermissions.clearAll() }
            }
            if (runCatching { store.deleteProfile(name); true }.getOrDefault(false)) forgetDeletedName(name)
        }
    }

    private fun forgetDeletedName(name: String) {
        val app = appContext ?: return
        val prefs = app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        synchronized(this) {
            val deleted = prefs.getStringSet(DELETED_PROFILES_KEY, emptySet()).orEmpty().toMutableSet()
            if (deleted.remove(name)) prefs.edit().putStringSet(DELETED_PROFILES_KEY, deleted).apply()
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post { block() }
    }

    @JvmStatic fun cookies(view: WebView): CookieManager =
        if (supportsProfiles()) WebViewCompat.getProfile(view).cookieManager else CookieManager.getInstance()

    @JvmStatic fun configureCookies(view: WebView) {
        synchronized(viewSessions) { liveViews.add(view) }
        val cookies = cookies(view)
        synchronized(viewSessions) { knownCookies.add(cookies) }
        cookies.setAcceptCookie(BrowserPrivacySettings.acceptFirstPartyCookies(view.context))
        cookies.setAcceptThirdPartyCookies(view, false)
    }

    @JvmStatic fun configureDefaultCookies(context: Context) {
        val cookies = CookieManager.getInstance()
        synchronized(viewSessions) { knownCookies.add(cookies) }
        cookies.setAcceptCookie(BrowserPrivacySettings.acceptFirstPartyCookies(context))
    }

    fun applyCookiePreferences(context: Context) {
        onMain {
            val views = synchronized(viewSessions) { liveViews.toList() }
            val managers = synchronized(viewSessions) { knownCookies.toList() }
            managers.forEach { manager -> runCatching { manager.setAcceptCookie(BrowserPrivacySettings.acceptFirstPartyCookies(context)) } }
            // Do not initialize WebView merely because a setting changed before any browser opened.
            views.filter(::allowRequest).forEach { view -> runCatching { configureCookies(view) } }
        }
    }

    /** Explicit confirmed action: only normal chat cookie jars; no default/Ghost cookies or site storage. */
    fun clearRegularChatCookies(context: Context, onComplete: (Boolean) -> Unit) {
        onMain {
            appContext = context.applicationContext
            if (!supportsProfiles()) { onComplete(false); return@onMain }
            val store = runCatching { ProfileStore.getInstance() }.getOrNull()
                ?: run { onComplete(false); return@onMain }
            val names = runCatching { store.allProfileNames.filter(::ordinaryProfileName).toSet() }
                .getOrElse { onComplete(false); return@onMain }
            if (names.size > MAX_CLEAR_PROFILES) { onComplete(false); return@onMain }
            cookieClears.restore(pendingCookieClears(context))
            cookieClears.reconcileExisting(names)
            val attempt = cookieClears.begin(names) ?: run { onComplete(false); return@onMain }
            // Persist only hashed names before revoking views or beginning asynchronous removal.
            if (!savePendingCookieClears(context, names)) {
                cookieClears.timedOut(attempt); onComplete(false); return@onMain
            }
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            var remaining = names.size
            var failed = false
            fun finish(success: Boolean) {
                if (done.compareAndSet(false, true)) onComplete(cookieClears.finish(attempt) && success)
            }
            if (remaining == 0) { finish(true); return@onMain }
            Handler(Looper.getMainLooper()).postDelayed({
                if (done.compareAndSet(false, true)) { cookieClears.timedOut(attempt); onComplete(false) }
            }, 5_000)
            names.forEach { name ->
                sessions.tokensFor(name).forEach { token ->
                    synchronized(retirementMessages) {
                        retirementMessages[token] = COOKIES_CLEARED_MESSAGE
                        if (retirementMessages.size > 64) retirementMessages.remove(retirementMessages.keys.first())
                    }
                    closeChatSession(token)
                }
                val profile = runCatching { store.getProfile(name) }.getOrNull()
                if (profile == null) {
                    cookieClears.failed(attempt, name)
                    failed = true; remaining--
                    if (remaining == 0) finish(false)
                } else try {
                    profile.cookieManager.removeAllCookies {
                        if (cookieClears.owns(attempt, name)) {
                            val retained = pendingCookieClears(context) - name
                            if (savePendingCookieClears(context, retained)) cookieClears.completed(attempt, name)
                            else { cookieClears.failed(attempt, name); failed = true }
                        }
                        remaining--
                        if (remaining == 0) finish(!failed)
                    }
                } catch (_: RuntimeException) {
                    cookieClears.failed(attempt, name)
                    failed = true; remaining--
                    if (remaining == 0) finish(false)
                }
            }
        }
    }

    @JvmStatic fun allowRequest(view: WebView): Boolean = synchronized(viewSessions) {
        view !in releasedViews && (viewSessions[view]?.let { token ->
            sessions.profile(token)?.let { !cookieClearBlocked(it) } == true
        } ?: true)
    }

    @JvmStatic fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain", "UTF-8", 204, "No Content", emptyMap(), ByteArrayInputStream(byteArrayOf()))

    @JvmStatic fun blockTelemetry(context: Context, url: String): Boolean = OnlinePrivacySettings.blocks(context, url)

    @JvmStatic fun blockResource(context: Context, request: WebResourceRequest): Boolean =
        !request.isForMainFrame && BrowserPrivacySettings.enabled(context) && HostRules.blocked(request.url.toString())

    @JvmStatic fun requestResponse(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (!allowRequest(view) || blockTelemetry(view.context, request.url.toString())) return blockedResponse()
        val policy = synchronized(viewSessions) { recovery.getOrPut(view) { BrowserAdBlockRecovery() } }
        if (request.isForMainFrame) policy.observe(request.url.toString())
        if (!policy.shouldBlock() || !blockResource(view.context, request)) return null
        policy.resourceBlocked()
        return blockedResponse()
    }

    fun beginDocument(view: WebView, url: String?) = synchronized(viewSessions) {
        recovery.getOrPut(view) { BrowserAdBlockRecovery() }.begin(url)
    }
    fun recoveryFor(view: WebView): BrowserAdBlockRecovery? = synchronized(viewSessions) { recovery[view] }

    private fun supportsProfiles(): Boolean = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    }.getOrDefault(false)

    private fun configureWorkers(profile: Profile, context: Context, profileName: String) {
        val controller = profile.serviceWorkerController
        controller.serviceWorkerWebSettings.allowFileAccess = false
        controller.serviceWorkerWebSettings.allowContentAccess = false
        controller.setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                if (!sessions.profileActive(profileName) || cookieClears.blocked(profileName) ||
                    (malformedClearMetadata && ordinaryProfileName(profileName)) ||
                    blockTelemetry(context, request.url.toString()) || blockResource(context, request)) blockedResponse() else null
        })
        controller.serviceWorkerWebSettings.blockNetworkLoads = false
    }

    private fun clearProfile(token: String, profile: Profile) {
        runCatching { profile.serviceWorkerController.serviceWorkerWebSettings.blockNetworkLoads = true }
        runCatching { profile.cookieManager.removeAllCookies(null) }
        runCatching { profile.webStorage.deleteAllData() }
        runCatching { profile.geolocationPermissions.clearAll() }
        synchronized(viewSessions) {
            // Removing an association must never downgrade a retired view to the default profile.
            viewSessions.entries.removeAll { entry ->
                if (entry.value == token) { releasedViews.add(entry.key); true } else false
            }
        }
    }

    private fun sweepOrphans() {
        if (swept || !supportsProfiles()) return
        swept = true
        val store = ProfileStore.getInstance()
        val deleted = appContext?.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
            ?.getStringSet(DELETED_PROFILES_KEY, emptySet()).orEmpty().toSet()
        deleted.forEach { name ->
            if (name.startsWith(BrowserProfileIdentity.CHAT_PREFIX) &&
                name.removePrefix(BrowserProfileIdentity.CHAT_PREFIX).matches(Regex("[a-f0-9]{64}")) && !sessions.profileActive(name)) {
                if (runCatching { store.deleteProfile(name); true }.getOrDefault(false)) forgetDeletedName(name)
            }
        }
        // Delete only this app's strict random transient profile namespaces; never reuse them.
        runCatching { store.allProfileNames.toList() }.getOrDefault(emptyList()).forEach { name ->
            val prefix = listOf(BrowserProfileIdentity.GHOST_PREFIX, BrowserProfileIdentity.GOOGLE_QUERY_PREFIX)
                .firstOrNull { name.startsWith(it) }
            if (prefix != null && name.removePrefix(prefix).matches(Regex("[a-f0-9]{32}")) &&
                !sessions.profileActive(name))
                runCatching { store.deleteProfile(name) }
        }
    }
}
