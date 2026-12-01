package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Non-exported, same-UID, disposable process. No chat model may coexist with this worker. */
class LocusWorkerService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val cancellation = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val hardStop = Executors.newSingleThreadScheduledExecutor()
    private val workerIdentityConfirmed = AtomicBoolean()
    private val lifetime = LocusWorkerLifetime(hardStop,
        { if (workerIdentityConfirmed.get()) Process.killProcess(Process.myPid()) }, 2_000L, 10_000L)
    private val handle = AtomicLong()
    private val cancelled = AtomicBoolean()
    private val retiring = AtomicBoolean()
    private val terminal = AtomicBoolean()
    @Volatile private var npuRequest = false
    @Volatile private var captureGeneration = 0L
    @Volatile private var workStartedAt = 0L
    private var client: Messenger? = null
    private var owner: IBinder? = null
    private var epoch: String? = null
    private var requestId = 0L
    @Volatile private var started = false
    @Volatile private var job: Job? = null
    private val ownerDeath = IBinder.DeathRecipient { retire() }
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.sendingUid != Process.myUid()) return@Handler true
        val data = message.data
        if (data.getInt("version") != LocusProtocol.VERSION) return@Handler true
        if (message.what == LocusProtocol.HELLO && owner == null) {
            val replyTo = message.replyTo ?: return@Handler true
            val identity = data.getString("epoch") ?: return@Handler true
            val id = data.getLong("requestId")
            if (identity.length != 36 || id <= 0) return@Handler true
            client = replyTo; owner = replyTo.binder; epoch = identity; requestId = id
            try { replyTo.binder.linkToDeath(ownerDeath, 0) } catch (_: RemoteException) { retire(); return@Handler true }
            reply(LocusProtocol.READY) { putInt("pid", Process.myPid()) }
        } else {
            if (owner == null || message.replyTo?.binder != owner || data.getString("epoch") != epoch ||
                data.getLong("requestId") != requestId) return@Handler true
            when (message.what) {
                LocusProtocol.GROUND -> {
                    if (started || retiring.get()) return@Handler true
                    started = true
                    data.classLoader = SharedMemory::class.java.classLoader
                    @Suppress("DEPRECATION") val memory = data.getParcelable<SharedMemory>("rgb")
                    if (memory == null) { fail("The capture was unavailable."); retire(); return@Handler true }
                    val width = data.getInt("width"); val height = data.getInt("height")
                    val generation = data.getLong("generation"); val hash = data.getString("sha256") ?: ""
                    val expression = data.getString("expression") ?: ""
                    val selectedCatalog = try {data.getString("npuCatalogId")?.let(LocusNpuCatalog::requireEntry)}
                    catch (_:Throwable) {memory.close();fail("No qualified local NPU installation is enabled.");retire();return@Handler true}
                    npuRequest=selectedCatalog!=null;captureGeneration=generation
                    if (!lifetime.onWorkStarted(LocusProtocol.TIMEOUT_MS)) { memory.close(); return@Handler true }
                    workStartedAt=SystemClock.elapsedRealtime()
                    executor.execute { execute(memory, width, height, generation, hash, expression,selectedCatalog) }
                }
                LocusProtocol.CANCEL, LocusProtocol.CLOSE -> retire()
            }
        }
        true
    })
    override fun onBind(intent: Intent): IBinder = endpoint.binder
    override fun onCreate() {
        super.onCreate()
        check(Application.getProcessName() == "$packageName:locus") { "LOCUS requires its private worker process." }
        workerIdentityConfirmed.set(true)
        lifetime.onBound(15_000L)
        // Bind without a timely HELLO/GROUND cannot keep a worker resident indefinitely.
        watchdog.schedule({ if (!started) retire() }, 15, TimeUnit.SECONDS)
    }
    private fun reply(what: Int, extra: Bundle.() -> Unit = {}) {
        val message = Message.obtain(null, what).apply { data = Bundle().apply {
            putInt("version", LocusProtocol.VERSION); putString("epoch", epoch); putLong("requestId", requestId); extra()
        } }
        try { client?.send(message) } catch (_: RemoteException) { retire() }
    }
    private fun fail(message: String) { if (terminal.compareAndSet(false, true)) reply(LocusProtocol.ERROR) { putString("message", message) } }
    private fun memoryInfo() = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
    private fun execute(memory: SharedMemory, width: Int, height: Int, generation: Long, hash: String, expression: String,
        selectedCatalog:LocusNpuCatalog.Entry?) {
        var lease: LocusOriginalBundleStore.Lease? = null
        var preparationLease:LocusPreparationStore.Lease? = null
        var compiledLease:LocusCompiledStore.Lease? = null
        val evidence=AtomicReference<File?>()
        var evidenceLease:LocusNpuEvidenceStore.Lease? = null
        var pendingResult:String? = null
        var pendingFailure:String? = null
        var resourcesClosed = false
        var rgb: ByteBuffer? = null
        val task = Job(); job = task
        val timeout = watchdog.schedule({ retire(); fail("Local vision took too long. Try a smaller capture or shorter description.") }, LocusProtocol.TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val pressure = watchdog.scheduleAtFixedRate({
            try {evidence.get()?.let(LocusNpuCatalog::checkEvidence)}
            catch (_:Throwable) {retire();fail("Local vision diagnostics exceeded their private bound.")}
            val info = memoryInfo()
            if (info.lowMemory || info.availMem < LocusProtocol.LOW_MEMORY_RESERVE_BYTES) {
                retire(); fail("Android is low on memory. Close unused apps and try again.")
            }
        }, 1, 1, TimeUnit.SECONDS)
        try {
            LocusProtocol.validateInput(width, height, memory.size.toLong(), expression)
            require(generation > 0 && hash.matches(Regex("[a-f0-9]{64}")))
            if (cancelled.get()) throw CancellationException("Cancelled")
            val info = memoryInfo()
            if (info.lowMemory || info.availMem < LocusProtocol.MIN_AVAILABLE_BYTES)
                throw IOException("Local vision needs at least 6 GiB of available memory. Close unused apps and try again.")
            check(LocusNative.available()) { "This APK does not include the native LOCUS runtime." }
            selectedCatalog?.verifyNativeLibraries(this) {if(cancelled.get())throw CancellationException("Cancelled")}
            LocusNative.loadLibrary()
            val control = if(selectedCatalog==null) LocusNative.nativeCreate() else {
                val remaining=LocusProtocol.TIMEOUT_MS-(SystemClock.elapsedRealtime()-workStartedAt)
                require(remaining>0);LocusNative.nativeCreateNpu(requestId,generation,remaining)
            }
            check(control != 0L);handle.set(control)
            if (cancelled.get()) cancelNative(control)
            runBlocking(task + Dispatchers.IO) {
                reply(LocusProtocol.PROGRESS) { putString("message", "Verifying local vision files…") }
                if(selectedCatalog==null) lease = LocusOriginalBundleStore(File(noBackupFilesDir, "locus-original")).acquireLease()
                else {
                    preparationLease=LocusPreparationAndroidStore.create(this@LocusWorkerService,selectedCatalog.preparation)
                        .acquireLease(LocusStoreCancellation {ensureActive();if(cancelled.get())throw CancellationException("Cancelled")})
                    ensureActive()
                    compiledLease=LocusCompiledAndroidStore.create(this@LocusWorkerService,selectedCatalog.plan)
                        .acquireLease(LocusStoreCancellation {ensureActive();if(cancelled.get())throw CancellationException("Cancelled")})
                    ensureActive()
                }
            }
            reply(LocusProtocol.PROGRESS) { putString("message", "Loading local vision…") }
            if(selectedCatalog==null) {
                val descriptor=requireNotNull(lease).nativeDescriptor()
                check(descriptor.format==LocusProtocol.FORMAT && descriptor.manifestSha256==LocusProtocol.MANIFEST_SHA)
                LocusNative.nativeLoad(control, requestId, descriptor.directory.absolutePath, descriptor.manifestSha256,
                    "bf16", LocusOriginalModelPlan.LOCUS_2B.totalBytes)
            }
            else {
                val compiled=requireNotNull(compiledLease).descriptor()
                val preparation=requireNotNull(preparationLease).descriptor()
                LocusRoutePolicy.requireSameInstallation(LocusRoutePolicy.InstalledCandidate(selectedCatalog.id,
                    selectedCatalog.plan.model,selectedCatalog.preparation.identity,selectedCatalog.id,true),preparation.plan,compiled.plan)
                evidenceLease=LocusNpuCatalog.freshEvidence(this,requestId,generation) {
                    if(cancelled.get())throw CancellationException("Cancelled")
                }
                evidence.set(requireNotNull(evidenceLease).directory)
                LocusNative.nativeLoadNpu(control,requestId,preparation.directory.absolutePath,preparation.plan.bundleManifestSha256,
                    preparation.plan.learnedFileSha256,LocusPreparationPlan.MAX_BYTES,selectedCatalog.id,compiled.directory.absolutePath,
                    requireNotNull(evidence.get()).absolutePath,LocusNpuCatalog.LeaseOwner(requireNotNull(preparationLease),requireNotNull(compiledLease)))
            }
            if (cancelled.get()) throw CancellationException("Cancelled")
            rgb = memory.mapReadOnly()
            check(rgb!!.isDirect && rgb!!.capacity().toLong() == width.toLong() * height * 3)
            reply(LocusProtocol.PROGRESS) { putString("message", "Finding the described area…") }
            val json = if(selectedCatalog==null) LocusNative.nativeGround(control, requestId, generation, width, height, rgb!!, expression)
                else LocusNative.nativeGroundNpu(control,requestId,generation,width,height,rgb!!,hash,expression)
            LocusResult.decode(json, requestId, generation, hash, width, height,
                selectedCatalog?.expectation ?: LocusExecutionExpectation.OriginalBf16)
            if (selectedCatalog==null) {
                if (!cancelled.get() && terminal.compareAndSet(false, true)) reply(LocusProtocol.RESULT) { putString("json", json) }
            } else pendingResult = json
        } catch (_: CancellationException) {
            if(selectedCatalog==null)fail("Local vision stopped.") else pendingFailure = "Local vision stopped."
        }
        catch (failure: Throwable) {
            // Native errors include bounded diagnostics but never image bytes or prompt text.
            val failureMessage = when (failure) {
                is IOException -> failure.message?.take(220) ?: "Local vision files could not be read."
                else -> "Local vision could not finish. Verify the model files or try a smaller capture."
            }
            if(selectedCatalog==null)fail(failureMessage) else pendingFailure = failureMessage
        } finally {
            // Keep an independent bound through native destruction and lease release.
            lifetime.teardownStarted()
            timeout.cancel(false); pressure.cancel(false); job = null
            try {
                // JNI owns Arc-backed registry handles; a previously dispatched cancel retains its owner.
                val control = handle.getAndSet(0)
                if (control != 0L) {if(npuRequest)LocusNative.nativeCloseNpu(control) else LocusNative.nativeClose(control)}
                rgb?.let { SharedMemory.unmap(it) }; memory.close()
                compiledLease?.close()
                preparationLease?.close()
                lease?.close()
                // The active diagnostic lock survives all native/mapped/model resources.
                evidenceLease?.finishAfterResourcesClosed()
                resourcesClosed = true
                // A queued terminal Binder message must reach the parent before process death.
                // CLOSE is the parent's acknowledgement; abandonment still has a finite deadline.
                lifetime.resourcesClosed()
            } catch (_: Throwable) { killWorker() }
        }
        // Normal terminal delivery cannot let a parent race retained diagnostic ownership.
        // Independent timeout/pressure retirement remains bounded by the existing lifetime guard.
        if (resourcesClosed && !cancelled.get()) {
            pendingFailure?.let { fail(it) }
            pendingResult?.let { json ->
                if (terminal.compareAndSet(false, true)) reply(LocusProtocol.RESULT) { putString("json", json) }
            }
        }
    }
    private fun retire() {
        if (!workerIdentityConfirmed.get()) return
        // This executor must remain runnable even if a cancellation handler or Binder send blocks.
        lifetime.requestRetirement()
        cancelled.set(true)
        if (!retiring.compareAndSet(false, true)) return
        job?.cancel()
        cancellation.execute { val control = handle.get(); if (control != 0L) runCatching {cancelNative(control)} }
        if (!started) killWorker()
    }
    private fun cancelNative(control:Long) {
        if(npuRequest)LocusNative.nativeCancelNpu(control,requestId,captureGeneration)
        else LocusNative.nativeCancel(control,requestId)
    }
    private fun killWorker() {
        if (workerIdentityConfirmed.get()) lifetime.killNow()
    }
    override fun onUnbind(intent: Intent): Boolean { retire(); return false }
    override fun onDestroy() { retire(); super.onDestroy() }
}
