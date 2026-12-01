package com.plasticbuild.ripple

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** One FD conversion in its own process. Never shares the inference process or app native state. */
class DirectOrcaConversionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val execution = Executors.newSingleThreadExecutor()
    private val cancellation = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private var privateProcess = false
    private var session: Session? = null
    private var startup: ScheduledFuture<*>? = null
    private class Session(val epoch: Long, val id: Long, val nonce: String, val reply: Messenger) {
        var job: Job? = null
        @Volatile var closing = false
        var death: IBinder.DeathRecipient? = null
    }
    private class Job(val session: Session, val source: ParcelFileDescriptor, val target: ParcelFileDescriptor, val end: Long) {
        val reason = AtomicInteger(0)
        val done = AtomicBoolean(false)
        @Volatile var nativeReady = false
        var deadline: ScheduledFuture<*>? = null
        var kill: ScheduledFuture<*>? = null
        fun current() {
            check(reason.get() == 0 && SystemClock.elapsedRealtime() < end)
        }
    }
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.sendingUid == Process.myUid()) receive(message)
        else DirectOrcaProtocol.closeReceived(message.data)
        true
    })
    override fun onCreate() {
        super.onCreate()
        privateProcess = Application.getProcessName() == packageName + ":modelprep" && applicationInfo.uid == Process.myUid()
        check(privateProcess && DirectHexagonAvailability.available())
        startup = watchdog.schedule({ killPrivate() }, 10, TimeUnit.SECONDS)
    }
    override fun onBind(intent: Intent?): IBinder = endpoint.binder // Intent contents are never used.
    private fun killPrivate() {
        if (privateProcess && Application.getProcessName() == packageName + ":modelprep") Process.killProcess(Process.myPid())
    }
    private fun reply(s: Session, what: Int, fill: Bundle.() -> Unit = {}) {
        val data = DirectOrcaProtocol.envelope(s.epoch, s.id, s.nonce).apply(fill)
        try { s.reply.send(Message.obtain(null, what).apply { this.data = data }) }
        catch (_: Exception) { s.closing = true; s.job?.let { cancel(it, DirectOrcaProtocol.STOPPED) } ?: killPrivate() }
    }
    private fun receive(message: Message) {
        val data = message.data
        // Only a validated CONVERT job may take descriptor ownership. Every
        // other route closes unexpected received duplicates, even rejected HELLO.
        if (message.what != DirectOrcaProtocol.CONVERT) DirectOrcaProtocol.closeReceived(data)
        if (message.what == DirectOrcaProtocol.HELLO) {
            try {
                check(session == null && DirectOrcaProtocol.fields(data, setOf("hostPid")))
                check(data.get("version") == DirectOrcaProtocol.VERSION && data.get("epoch") is Long && data.getLong("epoch") > 0 &&
                    data.get("id") is Long && data.getLong("id") > 0 && data.get("nonce") is String &&
                    data.getString("nonce")!!.matches(Regex("[a-f0-9]{32}")) && data.get("hostPid") is Int &&
                    data.getInt("hostPid") > 0 && data.getInt("hostPid") != Process.myPid())
                val s = Session(data.getLong("epoch"), data.getLong("id"), data.getString("nonce")!!, checkNotNull(message.replyTo))
                val death = IBinder.DeathRecipient { main.post {
                    if (session === s) { s.closing = true; s.job?.let { cancel(it, DirectOrcaProtocol.STOPPED) } ?: killPrivate() }
                } }
                s.reply.binder.linkToDeath(death, 0); s.death = death; session = s; startup?.cancel(false)
                reply(s, DirectOrcaProtocol.READY) { putInt("pid", Process.myPid()); putString("process", Application.getProcessName()) }
            } catch (_: Exception) { /* no native work or caller descriptors were admitted */ }
            return
        }
        val s = session
        if (s == null || message.replyTo?.binder != s.reply.binder || !DirectOrcaProtocol.matches(data, s.epoch, s.id, s.nonce)) {
            if (message.what == DirectOrcaProtocol.CONVERT) DirectOrcaProtocol.closeReceived(data)
            return
        }
        when (message.what) {
            DirectOrcaProtocol.CONVERT -> {
                if (s.closing || s.job != null || !DirectOrcaProtocol.fields(data, setOf("source", "target", "timeoutMs")) ||
                    data.get("timeoutMs") !is Long || data.getLong("timeoutMs") !in 100L..DirectOrcaProtocol.MAX_TOTAL_MS) {
                    DirectOrcaProtocol.closeReceived(data); reply(s, DirectOrcaProtocol.RESULT) { putInt("code", DirectOrcaProtocol.FAILED); putInt("stage", DirectOrcaResponseDiagnostics.ServiceStage.CONVERT_FIELDS.wire) }; return
                }
                var source: ParcelFileDescriptor? = null; var target: ParcelFileDescriptor? = null
                try {
                    source = DirectOrcaProtocol.descriptor(data, "source"); target = DirectOrcaProtocol.descriptor(data, "target")
                    val job = Job(s, source, target, SystemClock.elapsedRealtime() + data.getLong("timeoutMs")); s.job = job
                    job.deadline = watchdog.schedule({ cancel(job, DirectOrcaProtocol.DEADLINE) }, data.getLong("timeoutMs"), TimeUnit.MILLISECONDS)
                    execution.execute { convert(job) }
                } catch (_: Exception) {
                    DirectOrcaProtocol.closeReceived(data)
                    try { target?.close() } catch (_: Exception) { }; try { source?.close() } catch (_: Exception) { }
                    reply(s, DirectOrcaProtocol.RESULT) { putInt("code", DirectOrcaProtocol.FAILED); putInt("stage", DirectOrcaResponseDiagnostics.ServiceStage.DESCRIPTORS.wire) }
                }
            }
            DirectOrcaProtocol.CANCEL -> if (DirectOrcaProtocol.fields(data, emptySet())) s.job?.let { cancel(it, DirectOrcaProtocol.STOPPED) }
            DirectOrcaProtocol.CLOSE -> if (DirectOrcaProtocol.fields(data, emptySet())) {
                s.closing = true
                val job = s.job
                if (job == null || job.done.get()) killPrivate() else cancel(job, DirectOrcaProtocol.STOPPED)
            }
        }
    }
    private fun cancel(job: Job, code: Int) {
        if (job.done.get()) { if (job.session.closing) killPrivate(); return }
        if (!job.reason.compareAndSet(0, code)) return
        // Independent watchdog cannot be held by a blocked native conversion/cancel.
        job.kill = watchdog.schedule({ if (!job.done.get() || job.session.closing) killPrivate() }, 2, TimeUnit.SECONDS)
        cancellation.execute {
            val until = SystemClock.elapsedRealtime() + 2_000L
            while (!job.done.get() && SystemClock.elapsedRealtime() < until) {
                if (job.nativeReady) try { OrcaQ5Native.cancel(job.session.id) } catch (_: Throwable) { }
                try { Thread.sleep(25) } catch (_: InterruptedException) { break }
            }
        }
    }
    private fun convert(job: Job) {
        var raw: ByteArray? = null; var code = DirectOrcaProtocol.FAILED; var descriptorsClosed = true
        var stage=DirectOrcaResponseDiagnostics.ServiceStage.NATIVE_LOAD
        try {
            job.current(); OrcaQ5Native.load(this, job::current); job.nativeReady = true; job.current()
            val remaining = job.end - SystemClock.elapsedRealtime(); check(remaining in 100L..DirectOrcaProtocol.MAX_TOTAL_MS)
            stage=DirectOrcaResponseDiagnostics.ServiceStage.NATIVE_CONVERT
            raw = OrcaQ5Native.convert(job.session.id, job.source.fd, job.target.fd,
                DirectOrcaProtocol.PINS.original.bytes, DirectOrcaProtocol.PINS.derived.bytes, remaining)
            stage=DirectOrcaResponseDiagnostics.ServiceStage.NATIVE_RESULT
            job.current(); check(raw.size in 1..DirectOrcaProtocol.MAX_RESULT); code = DirectOrcaProtocol.OK
        } catch (_: Throwable) {
            code = job.reason.get().takeIf { it != 0 } ?: DirectOrcaProtocol.FAILED
        } finally {
            try { job.target.close() } catch (_: Exception) { descriptorsClosed = false }
            try { job.source.close() } catch (_: Exception) { descriptorsClosed = false }
            job.done.set(true); job.deadline?.cancel(false); job.kill?.cancel(false)
            if (!descriptorsClosed) {
                if (code == DirectOrcaProtocol.OK) stage=DirectOrcaResponseDiagnostics.ServiceStage.FD_RETIRE
                code = DirectOrcaProtocol.FAILED
            }
            val result = raw; val finalStage=stage; val finalCode = if (job.reason.get() == 0) code else job.reason.get()
            main.post {
                reply(job.session, DirectOrcaProtocol.RESULT) {
                    putInt("code", finalCode); putInt("stage", finalStage.wire)
                    if (finalCode == DirectOrcaProtocol.OK && result != null) putByteArray("nativeResult", result)
                }
                if (job.session.closing || job.reason.get() != 0 || !descriptorsClosed) killPrivate()
            }
        }
    }
    override fun onDestroy() {
        startup?.cancel(false)
        session?.let { s ->
            try { s.death?.let { s.reply.binder.unlinkToDeath(it, 0) } } catch (_: Exception) { }
            s.closing = true
            val job = s.job
            if (job != null && !job.done.get()) cancel(job, DirectOrcaProtocol.STOPPED)
            else { execution.shutdown(); cancellation.shutdown(); watchdog.shutdown(); killPrivate() }
        }
        super.onDestroy()
    }
}
