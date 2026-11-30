package com.plasticbuild.ripple

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.auth.AuthTabCallback
import androidx.browser.auth.AuthTabIntent
import androidx.browser.auth.AuthTabSession
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/** Native owner of one transient browser workspace. Optional page OCR is memory-only. */
class OfflinePdfActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { job -> Thread(job, "offline-pdf-start") }
    private var server: OfflinePdfServer? = null
    private var assetLease: java.io.Closeable? = null
    private var lease: String? = null
    private var closed = false
    private var launched = false
    private var selectedProvider: String? = null
    private var guardTimeout: Runnable? = null
    private var bindingTimeout: Runnable? = null
    private var connection: CustomTabsServiceConnection? = null
    private var serviceBound = false
    private var session: AuthTabSession? = null
    private var keepAlive: String? = null
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android may retain the result child when recreating its native owner.
        // Restore its ownership before the private workspace fails closed below.
        launched = savedInstanceState?.getBoolean(STATE_BROWSER_LAUNCHED, false) == true
        lease = savedInstanceState?.getString(OfflinePdfWorkspace.EXTRA_LEASE)
            ?: intent.getStringExtra(OfflinePdfWorkspace.EXTRA_LEASE)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(32, 40, 32, 40); setBackgroundColor(Color.rgb(20, 24, 31))
        }
        status = TextView(this).apply {
            text = "Opening private offline PDF tools…"; textSize = 18f
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        panel.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(Button(this).apply { text = "Close"; setOnClickListener { endWorkspace(); finish() } })
        setContentView(panel)
        // A process-restored tab cannot resume a private document or a dead random-port server.
        if (savedInstanceState != null) { fail("This private PDF workspace ended. Close and open PDF tools again."); return }
        if (lease == null) { fail("Open PDF tools from Ripple to start a private workspace."); return }
        if (!DocumentToolPack.installed(this) && !DocumentToolPack.bundled(this)) { fail(DocumentToolPack.INSTALL_MESSAGE); return }
        val engine = try { PdfOcrSettings.fromLaunchIntent(intent) } catch (_: Exception) {
            fail("The PDF OCR choice is invalid. Close and open PDF tools again."); return
        }
        val provider = provider(this)
        if (provider == null) {
            fail("Offline document tools require a browser with private Auth Tabs. Update Chrome or choose a compatible browser, then try again. No document was opened.")
            return
        }
        selectedProvider = provider
        io.execute {
            var held: java.io.Closeable? = null
            try {
                if (!DocumentToolPack.installed(this@OfflinePdfActivity) && DocumentToolPack.bundled(this@OfflinePdfActivity)) {
                    main.post { if (!closed && !isFinishing) status.text = "Setting up the included document tools…" }
                    kotlinx.coroutines.runBlocking { DocumentToolPack.prepare(this@OfflinePdfActivity) }
                }
                if (!DocumentToolPack.installed(this@OfflinePdfActivity)) {
                    main.post { if (!closed && !isFinishing) fail(DocumentToolPack.INSTALL_MESSAGE) }
                    return@execute
                }
                held = DocumentToolPack.lease(this)
                DocumentToolPack.open(this, OfflinePdfAssets.ROOT + "index.html").use { }
                // Main process freezes this extra: :pdf preferences may have a stale cache.
                val prepared = OfflinePdfServer(PdfNativeOcr.create(this, engine)) { name -> DocumentToolPack.open(this, name) }
                val preparedLease = requireNotNull(held)
                main.post {
                    if (closed || isFinishing || isDestroyed) try { prepared.close() } finally { preparedLease.close() }
                    else { server = prepared; assetLease = preparedLease; bindBrowser(provider) }
                }
            } catch (_: Exception) {
                held?.close()
                main.post { if (!closed && !isFinishing) fail("The offline PDF tools could not start. Your chat and files are unchanged.") }
            }
        }
    }

    private fun bindBrowser(provider: String) {
        val timeout = Runnable { if (!closed && session == null) fail("The private browser did not respond. Close and try again.") }
        bindingTimeout = timeout; main.postDelayed(timeout, 4_000)
        val binding = object : CustomTabsServiceConnection() {
            override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
                main.removeCallbacks(timeout)
                if (closed || isFinishing) return
                if (name.packageName != provider) { fail("The private browser connection changed. Close and try again."); return }
                val prepared = client.newAuthTabSession(object : AuthTabCallback {
                    override fun onNavigationEvent(event: Int, extras: Bundle) = Unit
                    override fun onExtraCallback(name: String, extras: Bundle) = Unit
                    override fun onExtraCallbackWithResult(name: String, extras: Bundle): Bundle = Bundle.EMPTY
                    override fun onWarmupCompleted(extras: Bundle) = Unit
                }, ContextCompat.getMainExecutor(this@OfflinePdfActivity))
                if (prepared == null) fail("The browser could not create a private PDF session. Close and try again.")
                else { session = prepared; protectLease(provider) { launchBrowser(provider) } }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (!closed) fail("The private browser connection ended. Close and open PDF tools again.")
            }
        }
        connection = binding
        serviceBound = runCatching { CustomTabsClient.bindCustomTabsServicePreservePriority(this, provider, binding) }.getOrDefault(false)
        if (!serviceBound) fail("A protected private browser connection could not open. Close and try again.")
    }

    private fun protectLease(provider: String, onReady: () -> Unit) {
        val token = lease ?: return fail("This PDF workspace is no longer active.")
        guardTimeout?.let(main::removeCallbacks)
        val timeout = Runnable {
            if (!closed && lease == token) fail("The private PDF workspace could not be protected. Close and try again.")
        }
        guardTimeout = timeout; main.postDelayed(timeout, 3_000)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                main.removeCallbacks(timeout)
                if (guardTimeout === timeout) guardTimeout = null
                if (closed || isFinishing || lease != token) return
                if (resultCode != RESULT_OK) fail("This PDF workspace has been replaced. Close and open PDF tools again.")
                else onReady()
            }
        }
        sendOrderedBroadcast(Intent(this, OfflinePdfGuardReceiver::class.java)
            .setAction(OfflinePdfGuardReceiver.RETARGET).putExtra(OfflinePdfGuardReceiver.TOKEN, token)
            .putExtra(OfflinePdfGuardReceiver.TARGET, provider), null, receiver, main, RESULT_CANCELED, null, null)
    }

    private fun launchBrowser(provider: String) {
        val workspace = server ?: return fail("This PDF workspace ended before it opened.")
        val browserSession = session ?: return fail("This private browser session has ended.")
        try {
            check(CustomTabsClient.isAuthTabSupported(this, provider) && CustomTabsClient.isEphemeralBrowsingSupported(this, provider))
            val tab = AuthTabIntent.Builder().setSession(browserSession).setEphemeralBrowsingEnabled(true).build()
            val route = intent.getStringExtra(OfflinePdfWorkspace.EXTRA_ROUTE)?.takeIf { value -> PdfWorkspace.entries.any { it.path == value } }
            tab.intent.setPackage(provider).data = Uri.parse(if (route == null) workspace.entryUrl else workspace.entryUrl.substringBeforeLast('/') + "/$route.html")
            // Manual visual tools close via the Auth toolbar. Its unused random
            // redirect scheme prevents a separate app from choosing our result.
            tab.intent.putExtra(AuthTabIntent.EXTRA_REDIRECT_SCHEME, "ripplemanual" + java.util.UUID.randomUUID().toString().replace("-", ""))
            launched = true
            status.text = "PDF tools are open in the private browser. Return to that workspace or close it here."
            @Suppress("DEPRECATION")
            startActivityForResult(tab.intent, BROWSER_REQUEST)
        } catch (_: Exception) {
            launched = false
            fail("A compatible private browser could not open. Update it and try again. No ordinary browser tab was opened.")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val replacement = intent.getStringExtra(OfflinePdfWorkspace.EXTRA_LEASE)
        if (closed || replacement == null) {
            releaseLease(replacement)
            finish()
            return
        }
        if (replacement == lease) return
        val previous = lease
        lease = replacement
        releaseLease(previous)
        guardTimeout?.let(main::removeCallbacks); guardTimeout = null
        // Reordering an existing owner must neither create another server nor reopen its document.
        // A minimized tab and its file picker can leave this Activity resumed while still active.
        val provider = selectedProvider
        if (session != null && provider != null) protectLease(provider) {
            if (!launched) launchBrowser(provider)
        }
    }
    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BROWSER_REQUEST) { launched = false; endWorkspace(); finish() }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        lease?.let { outState.putString(OfflinePdfWorkspace.EXTRA_LEASE, it) }
        outState.putBoolean(STATE_BROWSER_LAUNCHED, launched)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { endWorkspace(); super.onDestroy() }

    private fun fail(message: String) { endWorkspace(); status.text = message }
    private fun endWorkspace() {
        if (closed) return
        closed = true; guardTimeout?.let(main::removeCallbacks); guardTimeout = null
        bindingTimeout?.let(main::removeCallbacks); bindingTimeout = null
        if (launched) {
            launched = false
            // Auth Tabs have no minimize action; close this owned result child before its parent.
            runCatching { finishActivity(BROWSER_REQUEST) }
        }
        OfflinePdfKeepAlive.end(keepAlive); keepAlive = null
        if (serviceBound) connection?.let { runCatching { unbindService(it) } }
        serviceBound = false; connection = null; session = null
        try { server?.close() } finally { server = null; assetLease?.close(); assetLease = null; io.shutdownNow() }
        releaseLease(lease)
        lease = null
    }

    private fun releaseLease(token: String?) {
        if (token != null) sendBroadcast(Intent(this, OfflinePdfGuardReceiver::class.java)
            .setAction(OfflinePdfGuardReceiver.RELEASE).putExtra(OfflinePdfGuardReceiver.TOKEN, token))
    }

    companion object {
        private const val BROWSER_REQUEST = 130
        private const val STATE_BROWSER_LAUNCHED = "offline_pdf_browser_launched"
        internal fun provider(context: Context): String? {
            val pm = context.packageManager
            val candidates = linkedSetOf<String>()
            @Suppress("DEPRECATION")
            pm.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://ripple.invalid/"))
                .addCategory(Intent.CATEGORY_BROWSABLE), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                ?.takeUnless { it == "android" }?.let(candidates::add)
            candidates.add("com.android.chrome")
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION), 0)
                .take(24).mapNotNull { it.serviceInfo?.packageName }.forEach(candidates::add)
            return candidates.firstOrNull { runCatching {
                CustomTabsClient.isAuthTabSupported(context, it) && CustomTabsClient.isEphemeralBrowsingSupported(context, it)
            }.getOrDefault(false) }
        }
    }
}
