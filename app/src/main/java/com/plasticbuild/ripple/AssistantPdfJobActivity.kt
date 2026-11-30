package com.plasticbuild.ripple

import android.content.ComponentName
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
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultCaller
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.browser.auth.AuthTabCallback
import androidx.browser.auth.AuthTabIntent
import androidx.browser.auth.AuthTabSession
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.core.app.ActivityCompat
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import java.util.concurrent.Executors

/** One chat-owned operation. Only a closed private Auth Tab may publish its verified result. */
class AssistantPdfJobActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { task -> Thread(task, "assistant-pdf-start") }
    private var ticket: AssistantPdfJobs.Ticket? = null
    private var server: AssistantPdfJobServer? = null
    private var assetLease: java.io.Closeable? = null
    private var connection: CustomTabsServiceConnection? = null
    private var session: AuthTabSession? = null
    private var provider: String? = null
    private var bound = false
    private var closed = false
    private var launched = false
    private var serviceReady = false
    private var serviceRequested = false
    private var lease: String? = null
    private var browserRequestCode: Int? = null
    private var bindingDeadline: Runnable? = null
    private lateinit var status: TextView

    // The public registry launch hook exposes the request code needed by
    // finishActivity on explicit cancellation. AuthTab's own result contract
    // still creates/parses the intent; no browser-private interface is used.
    private val browserRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                     input: I, options: ActivityOptionsCompat?) {
            browserRequestCode = requestCode
            ActivityCompat.startActivityForResult(this@AssistantPdfJobActivity,
                contract.createIntent(this@AssistantPdfJobActivity, input), requestCode, options?.toBundle())
        }
    }
    private val browserCaller = object : ActivityResultCaller {
        override fun <I, O> registerForActivityResult(contract: ActivityResultContract<I, O>,
                                                     callback: ActivityResultCallback<O>): ActivityResultLauncher<I> =
            this@AssistantPdfJobActivity.registerForActivityResult(contract, browserRegistry, callback)
        override fun <I, O> registerForActivityResult(contract: ActivityResultContract<I, O>,
                                                     registry: ActivityResultRegistry,
                                                     callback: ActivityResultCallback<O>): ActivityResultLauncher<I> =
            this@AssistantPdfJobActivity.registerForActivityResult(contract, registry, callback)
    }
    private val browserLauncher = AuthTabIntent.registerActivityResultLauncher(browserCaller, ::browserReturned)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browserRegistry.onRestoreInstanceState(savedInstanceState?.getBundle(STATE_REGISTRY))
        browserRequestCode = savedInstanceState?.takeIf { it.containsKey(STATE_REQUEST) }?.getInt(STATE_REQUEST)
        launched = savedInstanceState?.getBoolean(STATE_LAUNCHED, false) == true
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(32, 40, 32, 40); setBackgroundColor(Color.rgb(20, 24, 31))
        }
        status = TextView(this).apply {
            text = "Preparing your document on this device…"; textSize = 18f
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        panel.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(Button(this).apply { text = "Cancel"; setOnClickListener { cancelAndFinish() } })
        setContentView(panel)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancelAndFinish()
        })
        val id = intent.getStringExtra(AssistantPdfJobs.EXTRA_ID)
        if (savedInstanceState != null) {
            // Input ownership is memory-only. A recreated owner cannot adopt a
            // partially completed private request or leave its result child alive.
            id?.let { AssistantPdfJobs.cancelActive(it, "This private document operation ended. Send the request again.") }
            cancelAndFinish(); return
        }
        val claimed = AssistantPdfJobs.claim(id) { main.post { cancelAndFinish() } }
        if (claimed == null) { cancelAndFinish(); return }
        ticket = claimed
        val selected = supportedProvider(this)
        if (selected == null) {
            failAndFinish("A browser with private Auth Tabs is required for this document operation. Update Chrome and try again.")
            return
        }
        provider = selected
        io.execute {
            var held: java.io.Closeable? = null
            try {
                held = DocumentToolPack.lease(this)
                DocumentToolPack.open(this, OfflinePdfAssets.ROOT + "ripple-assistant-pdf.html").use { }
                val prepared = AssistantPdfJobServer(
                    plan = claimed.plan, inputs = claimed.inputs,
                    openAsset = { name -> DocumentToolPack.open(this, name) },
                    progress = claimed::progress, complete = claimed::pendingOutputs, failed = claimed::fail,
                    nativeOcr = PdfNativeOcr.create(this@AssistantPdfJobActivity))
                val preparedLease = requireNotNull(held)
                main.post {
                    if (closed || isFinishing || isDestroyed) try { prepared.close() } finally { preparedLease.close() }
                    else { server = prepared; assetLease = preparedLease; bindBrowser(selected) }
                }
            } catch (_: Exception) {
                held?.close()
                main.post { failAndFinish("The private document engine could not start. Your original files are unchanged.") }
            }
        }
    }

    private fun bindBrowser(selected: String) {
        val deadline = Runnable { if (!closed && session == null) failAndFinish("The private browser did not respond. Try the document request again.") }
        bindingDeadline = deadline; main.postDelayed(deadline, 5_000)
        val binding = object : CustomTabsServiceConnection() {
            override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
                if (closed || isFinishing || name.packageName != selected) return
                main.removeCallbacks(deadline); bindingDeadline = null
                val prepared = client.newAuthTabSession(object : AuthTabCallback {
                    override fun onNavigationEvent(event: Int, extras: Bundle) = Unit
                    override fun onExtraCallback(name: String, extras: Bundle) = Unit
                    override fun onExtraCallbackWithResult(name: String, extras: Bundle): Bundle = Bundle.EMPTY
                    override fun onWarmupCompleted(extras: Bundle) = Unit
                }, ContextCompat.getMainExecutor(this@AssistantPdfJobActivity))
                if (prepared == null) failAndFinish("The browser could not create a private document session.")
                else { session = prepared; launchWhenResumed() }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (!closed) failAndFinish("The private browser connection ended. Your original files are unchanged.")
            }
        }
        connection = binding
        bound = runCatching { CustomTabsClient.bindCustomTabsServicePreservePriority(this, selected, binding) }.getOrDefault(false)
        if (!bound) failAndFinish("The private browser could not connect. No ordinary browser tab was opened.")
    }

    override fun onPostResume() { super.onPostResume(); launchWhenResumed() }
    private fun launchWhenResumed() {
        if (closed || launched || isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val work = ticket ?: return
        val browser = session ?: return
        val workspace = server ?: return
        val selected = provider ?: return
        if (!serviceRequested) {
            serviceRequested = true
            AssistantPdfJobKeepAliveService.begin(this, work.id,
                onReady = { if (!closed) { serviceReady = true; launchWhenResumed() } },
                onFailure = { message -> cancelAndFinish(message) })
            return
        }
        if (!serviceReady) return
        try {
            // The feature query is repeated at the launch boundary. AuthTab can
            // otherwise fall back internally to a regular Custom Tab.
            check(CustomTabsClient.isAuthTabSupported(this, selected) &&
                CustomTabsClient.isEphemeralBrowsingSupported(this, selected))
            val auth = AuthTabIntent.Builder().setSession(browser).setEphemeralBrowsingEnabled(true).build()
            auth.intent.setPackage(selected)
            lease = ExternalActivityGuard.begin(this, selected)
            launched = true
            status.text = "Working on your document. The result will return to this chat when its private session closes."
            auth.launch(browserLauncher, Uri.parse(workspace.entryUrl), work.redirectScheme)
        } catch (_: Exception) {
            failAndFinish("The private document browser could not open. No ordinary browser tab was opened.")
        }
    }

    private fun browserReturned(result: AuthTabIntent.AuthResult) {
        if (closed) return
        launched = false
        val work = ticket
        // Close the transport/foreground owner before completing the waiting
        // chat turn. Browser RESULT_OK is delivered after its Activity finishes.
        closeResources()
        if (result.resultCode == AuthTabIntent.RESULT_OK) work?.browserReturned(result.resultUri)
        else work?.cancel()
        finish()
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!browserRegistry.dispatchResult(requestCode, resultCode, data)) super.onActivityResult(requestCode, resultCode, data)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra(AssistantPdfJobs.EXTRA_ID) != ticket?.id) cancelAndFinish()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle(STATE_REGISTRY, Bundle().also(browserRegistry::onSaveInstanceState))
        browserRequestCode?.let { outState.putInt(STATE_REQUEST, it) }
        outState.putBoolean(STATE_LAUNCHED, launched)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        if (!closed) {
            val work = ticket
            closeResources()
            work?.cancel()
        }
        super.onDestroy()
    }

    private fun cancelAndFinish(message: String = "Document processing was canceled. Your original files are unchanged.") {
        if (closed) return
        val work = ticket
        closeResources()
        work?.cancel(message)
        finish()
    }
    private fun failAndFinish(message: String) {
        if (closed) return
        val work = ticket
        closeResources()
        work?.unavailable(message)
        finish()
    }
    private fun closeResources() {
        if (closed) return
        closed = true
        bindingDeadline?.let(main::removeCallbacks); bindingDeadline = null
        if (launched) {
            launched = false
            browserRequestCode?.let { code -> runCatching { finishActivity(code) } }
        }
        ticket?.id?.let { AssistantPdfJobKeepAliveService.end(this, it) }
        if (bound) connection?.let { runCatching { unbindService(it) } }
        bound = false; connection = null; session = null
        try { server?.close() } finally { server = null; assetLease?.close(); assetLease = null; io.shutdownNow() }
        ExternalActivityGuard.finish(this, lease); lease = null
        ticket = null
    }

    companion object {
        private const val STATE_REGISTRY = "assistant_pdf_result_registry"
        private const val STATE_REQUEST = "assistant_pdf_browser_request"
        private const val STATE_LAUNCHED = "assistant_pdf_browser_launched"
        internal fun supportedProvider(context: android.content.Context): String? {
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
