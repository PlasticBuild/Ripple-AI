package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One-shot private-process lease. Only Binder death releases an accepted bind. */
internal class DirectOrcaConverterClient(context: Context, private val id: Long) : DirectOrcaPreparation.Lease {
    private val app = context.applicationContext
    private val component = ComponentName(app, DirectOrcaConversionService::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private val epoch = (random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1)
    private val nonce = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val cancelled = AtomicBoolean(false)
    private val entered = AtomicBoolean(false)
    private val ready = CompletableDeferred<Unit>()
    private val answer = CompletableDeferred<DirectOrcaPreparation.NativeResult>()
    private val death = CompletableDeferred<Unit>()
    private var remote: Messenger? = null
    private var remoteDeath: IBinder.DeathRecipient? = null
    private var bound = false
    private var bindAttempted = false
    private var bindExplicitlyRefused = false
    private var closing = false
    private var dispatched = false
    private var observedPid = 0

    private val receiver = Messenger(Handler(Looper.getMainLooper()) { message -> receiveResponse(message) })
    internal fun receiveResponse(message: Message): Boolean {
        if (message.sendingUid != app.applicationInfo.uid) return true
        var stage=DirectOrcaResponseDiagnostics.ReceiverStage.READY_FIELDS
        var serviceStage: DirectOrcaResponseDiagnostics.ServiceStage? = null
        var serviceCode: Int? = null
        var nativeFailure=DirectOrcaResponseDiagnostics.NativeFailure.NONE
        try {
            val data = message.data
            if (!DirectOrcaProtocol.matches(data, epoch, id, nonce) || death.isCompleted) return true
            when (message.what) {
                DirectOrcaProtocol.READY -> {
                    check(DirectOrcaProtocol.fields(data, setOf("pid", "process")) && !ready.isCompleted)
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.READY_PID
                    val pid = data.get("pid"); check(pid is Int && pid > 0 && pid != Process.myPid())
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.READY_PROCESS
                    check(data.get("process") == app.packageName + ":modelprep")
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.READY_OWN_PROCESS
                    val manager = checkNotNull(app.getSystemService(ActivityManager::class.java))
                    check(manager.runningAppProcesses.orEmpty().any {
                        it.uid == app.applicationInfo.uid && it.pid == pid && it.processName == app.packageName + ":modelprep"
                    })
                    observedPid = pid; ready.complete(Unit)
                    if (closing || cancelled.get()) send(DirectOrcaProtocol.CLOSE)
                }
                DirectOrcaProtocol.RESULT -> {
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.RESULT_STATE
                    check(dispatched && !answer.isCompleted && data.get("code") is Int)
                    val code = data.getInt("code")
                    serviceCode=code.takeIf { it in DirectOrcaProtocol.OK..DirectOrcaProtocol.DEADLINE }
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.RESULT_FIELDS
                    serviceStage=DirectOrcaResponseDiagnostics.ServiceStage.from(data.get("stage"))
                    check(code in DirectOrcaProtocol.OK..DirectOrcaProtocol.DEADLINE && serviceStage != null &&
                        DirectOrcaProtocol.fields(data, if (code == DirectOrcaProtocol.OK) setOf("code", "stage", "nativeResult") else setOf("code", "stage")))
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.RESULT_CODE
                    if (code == DirectOrcaProtocol.STOPPED && cancelled.get()) {
                        answer.completeExceptionally(CancellationException("Model preparation stopped"))
                        return true
                    }
                    if (code != DirectOrcaProtocol.OK) throw IOException(if (code == DirectOrcaProtocol.DEADLINE)
                        "Model preparation timed out" else "Model preparation did not finish")
                    stage=DirectOrcaResponseDiagnostics.ReceiverStage.RESULT_NATIVE
                    val bytes = checkNotNull(data.getByteArray("nativeResult"))
                    try {
                        nativeFailure=DirectOrcaResponseDiagnostics.nativeFailure(bytes)
                        answer.complete(decodeNative(bytes))
                    } finally { bytes.fill(0) }
                }
            }
        } catch (failure: Exception) {
            val rejected=DirectOrcaResponseDiagnostics.rejected(stage,serviceStage,serviceCode,nativeFailure,failure)
            if (!ready.isCompleted) ready.completeExceptionally(rejected)
            answer.completeExceptionally(rejected)
            cancel()
        }
        return true
    }
    private fun processDied(binder: IBinder) {
        if (remote?.binder != binder || binder.isBinderAlive) return
        death.complete(Unit)
        if (!ready.isCompleted) ready.completeExceptionally(IOException("Model preparation process ended"))
        if (!answer.isCompleted) answer.completeExceptionally(IOException("Model preparation process ended"))
        unbind()
    }
    private fun unbind() {
        val old = remote
        try { remoteDeath?.let { old?.binder?.unlinkToDeath(it, 0) } } catch (_: Exception) { }
        remoteDeath = null; remote = null
        if (bound) { bound = false; try { app.unbindService(connection) } catch (_: IllegalArgumentException) { } }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (name != component || death.isCompleted || remote != null) {
                answer.completeExceptionally(IOException("Model preparation connection changed")); return
            }
            remote = Messenger(binder)
            val listener = IBinder.DeathRecipient { main.post { processDied(binder) } }
            remoteDeath = listener
            try {
                binder.linkToDeath(listener, 0)
                send(DirectOrcaProtocol.HELLO) { putInt("hostPid", Process.myPid()) }
                if (closing || cancelled.get()) send(DirectOrcaProtocol.CLOSE)
            } catch (_: Exception) {
                if (!binder.isBinderAlive) processDied(binder)
                else answer.completeExceptionally(IOException("Model preparation connection failed"))
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            val binder = remote?.binder
            if (binder != null && !binder.isBinderAlive) processDied(binder)
            else { answer.completeExceptionally(IOException("Model preparation disconnected")); cancel() }
        }
        override fun onBindingDied(name: ComponentName) {
            val binder = remote?.binder
            if (binder != null && !binder.isBinderAlive) processDied(binder)
            else { answer.completeExceptionally(IOException("Model preparation binding ended")); cancel() }
        }
        override fun onNullBinding(name: ComponentName) {
            answer.completeExceptionally(IOException("Model preparation service unavailable")); cancel()
        }
    }
    private fun send(what: Int, fill: Bundle.() -> Unit = {}) {
        val messenger = checkNotNull(remote)
        messenger.send(Message.obtain(null, what).apply {
            replyTo = receiver; data = DirectOrcaProtocol.envelope(epoch, id, nonce).apply(fill)
        })
    }
    override fun cancel() {
        cancelled.set(true) // Persistent before bind/HELLO/native publication.
        main.post {
            if (!death.isCompleted && remote != null) try { send(DirectOrcaProtocol.CANCEL) } catch (_: Exception) { }
        }
    }
    override suspend fun run(source: DirectOrcaPreparation.Handle, pending: DirectOrcaPreparation.Pending,
        pins: DirectOrcaPreparation.Pins, current: () -> Unit): DirectOrcaPreparation.NativeResult {
        check(entered.compareAndSet(false, true)); check(pins == DirectOrcaProtocol.PINS)
        val context = currentCoroutineContext()
        fun valid() {
            context.ensureActive(); current()
            if (cancelled.get()) throw CancellationException("Model preparation stopped")
        }
        val end = SystemClock.elapsedRealtime() + DirectOrcaProtocol.MAX_TOTAL_MS
        fun remaining() = (end - SystemClock.elapsedRealtime()).also { check(it > 0) }
        try {
            valid()
            return withContext(Dispatchers.Main.immediate) {
                valid(); check(!closing && !bound && !death.isCompleted)
                bindAttempted = true; bound = true
                // An exception can follow an uncertain remote effect. Preserve
                // tracking until real death; only explicit false is no-effect.
                val accepted = app.bindService(Intent(app, DirectOrcaConversionService::class.java), connection, Context.BIND_AUTO_CREATE)
                if (!accepted) {
                    bound = false; bindExplicitlyRefused = true
                    throw IOException("Model preparation service unavailable")
                }
                withTimeout(minOf(10_000L, remaining())) { ready.await() }
                valid(); check(observedPid > 0)
                val budget = remaining() - DirectOrcaProtocol.CLEANUP_RESERVE_MS
                check(budget >= 100)
                ParcelFileDescriptor.fromFd(source.fd).use { a ->
                    ParcelFileDescriptor.fromFd(pending.fd).use { b ->
                        valid()
                        dispatched = true // Send failure is uncertain delivery, never a no-dispatch proof.
                        send(DirectOrcaProtocol.CONVERT) {
                            putParcelable("source", a); putParcelable("target", b); putLong("timeoutMs", budget)
                        }
                    }
                }
                val value = withTimeout(remaining() - DirectOrcaProtocol.CLEANUP_RESERVE_MS) { answer.await() }
                valid(); value
            }
        } catch (failure: Throwable) { cancel(); throw failure }
    }
    override suspend fun retire(): Boolean = withContext(Dispatchers.Main.immediate + NonCancellable) {
        closing = true
        if (noBindEffectProven()) return@withContext true
        if (death.isCompleted) { unbind(); return@withContext true }
        if (remote != null) try { send(DirectOrcaProtocol.CLOSE) } catch (_: Exception) { }
        // An accepted bind/uncertain send stays tracked, including original FDs in
        // the adapter, unless this exact Binder death is observed. No CLOSED flag.
        withTimeoutOrNull(4_500L) { death.await() } != null
    }
    internal fun noBindEffectProven(): Boolean = !bindAttempted || bindExplicitlyRefused

    class Factory(context: Context) : DirectOrcaPreparation.Converter {
        private val app = context.applicationContext
        override fun reserve(id: Long): DirectOrcaPreparation.Lease {
            check(id > 0 && DirectHexagonAvailability.available() && Application.getProcessName() == app.packageName)
            return DirectOrcaConverterClient(app, id)
        }
    }
    companion object {
        internal fun decodeNative(bytes: ByteArray): DirectOrcaPreparation.NativeResult {
            require(bytes.size in 1..DirectOrcaProtocol.MAX_RESULT)
            val text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val result = JSONObject(text)
            val expected = setOf("schema", "converterVersion", "completed", "failureCode", "restartRequired", "sourceBytes", "targetBytes",
                "tensors", "q5Tensors", "blocks", "unchangedPayloadBytes", "everyOutputByteReadBack", "ownDuplicateFdsClosed",
                "callerFdsClosed", "sourceSha256Verified", "targetSha256Verified", "publicationPerformed", "inferencePerformed")
            check(result.keys().asSequence().toSet() == expected)
            check(result.get("schema") == 1 && result.get("converterVersion") == 1 && result.get("completed") == true &&
                result.get("failureCode") === JSONObject.NULL && result.get("restartRequired") == false)
            for (key in setOf("everyOutputByteReadBack", "ownDuplicateFdsClosed")) check(result.get(key) == true)
            for (key in setOf("callerFdsClosed", "sourceSha256Verified", "targetSha256Verified", "publicationPerformed", "inferencePerformed"))
                check(result.get(key) == false)
            fun integer(key: String): Long {
                val value = result.get(key); check(value is Int || value is Long)
                return (value as Number).toLong()
            }
            check(integer("sourceBytes") == DirectOrcaProtocol.PINS.original.bytes && integer("targetBytes") == DirectOrcaProtocol.PINS.derived.bytes)
            check(integer("tensors") == 291L && integer("q5Tensors") == 225L && integer("blocks") == 206_471_168L)
            check(integer("unchangedPayloadBytes") in 1L..DirectOrcaProtocol.PINS.original.bytes)
            return DirectOrcaPreparation.NativeResult(true, true, true, false,
                DirectOrcaProtocol.PINS.original.bytes, DirectOrcaProtocol.PINS.derived.bytes)
        }
    }
}
