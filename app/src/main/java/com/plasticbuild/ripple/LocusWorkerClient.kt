package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** One bind, one request, then proven process death. Never used as an idle model cache. */
internal class LocusWorkerClient(context: Context, private val npuCatalogId:String? = null) : LocalExclusiveResidentGate.Owner {
    private val app = context.applicationContext
    private val epoch = UUID.randomUUID().toString()
    private val requestId = requests.incrementAndGet()
    // Resolve from trusted code before binding. Result JSON can never select its own validator.
    private val selectedCatalog = npuCatalogId?.let(LocusNpuCatalog::requireEntry)
    private val executionExpectation = selectedCatalog?.expectation ?: LocusExecutionExpectation.OriginalBf16
    private val ready = CompletableDeferred<Unit>()
    private val result = CompletableDeferred<String>()
    private val dead = CompletableDeferred<Unit>()
    private var service: Messenger? = null
    private var binder: IBinder? = null
    private var bindingAccepted = false
    private var bindAttempted = false
    private var retiring = false
    @Volatile private var cancelled = false
    private var used = false
    private var progress: ((String) -> Unit)? = null
    private val death = IBinder.DeathRecipient {
        Handler(Looper.getMainLooper()).post {
            dead.complete(Unit)
            val failure = IOException("The local vision worker stopped. You can try again.")
            ready.completeExceptionally(failure); result.completeExceptionally(failure)
        }
    }
    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        val data = message.data
        if (message.sendingUid != Process.myUid() || data.getInt("version") != LocusProtocol.VERSION ||
            data.getString("epoch") != epoch || data.getLong("requestId") != requestId) return@Handler true
        when (message.what) {
            LocusProtocol.READY -> {
                val pid = data.getInt("pid")
                if (pid <= 0 || pid == Process.myPid()) {
                    val failure = IOException("Invalid local vision process.")
                    ready.completeExceptionally(failure); result.completeExceptionally(failure)
                }
                else { ready.complete(Unit); if (retiring) send(LocusProtocol.CLOSE) else if (cancelled) send(LocusProtocol.CANCEL) }
            }
            LocusProtocol.PROGRESS -> data.getString("message")?.takeIf { it.length <= 120 }?.let { progress?.invoke(it) }
            LocusProtocol.RESULT -> data.getString("json")?.takeIf { it.toByteArray().size <= LocusProtocol.MAX_RESULT_BYTES }
                ?.let { result.complete(it) } ?: result.completeExceptionally(IOException("Invalid local vision result."))
            LocusProtocol.ERROR -> result.completeExceptionally(IOException(data.getString("message")?.take(240)
                ?: "Local vision could not finish. You can try again."))
        }
        true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, remote: IBinder) {
            binder = remote
            try {
                remote.linkToDeath(death, 0)
                service = Messenger(remote)
                send(LocusProtocol.HELLO)
                if (retiring) send(LocusProtocol.CLOSE)
            } catch (_: DeadObjectException) { death.binderDied() }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            // Disconnection alone is not proof of process death. A linked Binder confirms it.
            result.completeExceptionally(IOException("The local vision connection was interrupted."))
        }
        override fun onBindingDied(name: ComponentName) {
            result.completeExceptionally(IOException("The local vision binding was retired."))
            if (binder?.isBinderAlive == false) death.binderDied()
        }
        override fun onNullBinding(name: ComponentName) {
            // Our non-null worker never returns this; retain uncertain residency rather than admit chat.
            ready.completeExceptionally(IOException("Local vision could not bind."))
        }
    }
    private fun send(what: Int, extra: Bundle.() -> Unit = {}) {
        val remote = service ?: return
        val message = Message.obtain(null, what).apply {
            replyTo = replies
            data = Bundle().apply {
                putInt("version", LocusProtocol.VERSION); putString("epoch", epoch); putLong("requestId", requestId); extra()
            }
        }
        try { remote.send(message) } catch (_: DeadObjectException) { death.binderDied() }
    }
    suspend fun ground(capture: LocusCapture, expression: String, onProgress: (String) -> Unit): LocusResult =
        withContext(Dispatchers.Main.immediate) {
            check(!used); used = true; progress = onProgress
            check(!retiring && !cancelled) { "Local vision was cancelled." }
            LocusProtocol.validateInput(capture.width, capture.height, capture.memory.size.toLong(), expression)
            withTimeout(LocusProtocol.TIMEOUT_MS + 10_000L) {
                bindAttempted = true
                bindingAccepted = app.bindService(Intent(app, LocusWorkerService::class.java), connection, Context.BIND_AUTO_CREATE)
                if (!bindingAccepted) {
                    dead.complete(Unit)
                    throw IOException("Android could not start local vision.")
                }
                withTimeout(10_000L) { ready.await() }
                check(!cancelled && !retiring) { "Local vision was cancelled." }
                send(LocusProtocol.GROUND) {
                    putLong("generation", capture.generation); putInt("width", capture.width); putInt("height", capture.height)
                    putString("sha256", capture.sha256); putString("expression", expression); putParcelable("rgb", capture.memory)
                    selectedCatalog?.let {putString("npuCatalogId",it.id)}
                }
                val json = result.await()
                LocusResult.decode(json, requestId, capture.generation, capture.sha256, capture.width, capture.height,executionExpectation)
            }
        }
    override fun cancel() {
        cancelled = true
        Handler(Looper.getMainLooper()).post { send(LocusProtocol.CANCEL) }
    }
    override suspend fun closeAndProveDeath() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        retiring = true; cancelled = true; progress = null
        if (!bindAttempted || !bindingAccepted) { dead.complete(Unit) }
        else { send(LocusProtocol.CANCEL); send(LocusProtocol.CLOSE) }
        // If this times out the resident gate retains this client and refuses another model load.
        withTimeout(LocusProtocol.JOIN_MS) { dead.await() }
        if (bindingAccepted) { runCatching { app.unbindService(connection) }; bindingAccepted = false }
        binder?.let { runCatching { it.unlinkToDeath(death, 0) } }; binder = null; service = null
    }
    companion object { private val requests = AtomicLong() }
}
