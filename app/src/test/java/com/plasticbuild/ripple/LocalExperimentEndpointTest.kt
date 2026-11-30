package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** Exercises the real client/Handler close path without loading JNI or a model. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [LocalExperimentEndpointTest.WorkerProcess::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LocalExperimentEndpointTest {
    @Implements(android.system.Os::class)
    class WorkerProcess {
        companion object {
            const val PID = 1_234_567
            var alive = false
            var checks = 0
            @JvmStatic @Implementation fun kill(pid: Int, signal: Int) {
                check(pid == PID && signal == 0) { "Only the synthetic worker may be queried" }
                checks++
                if (!alive) throw ErrnoException("kill", OsConstants.ESRCH)
            }
        }
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val task = scope.async(start = CoroutineStart.UNDISPATCHED, block = block)
            var steps = 0
            while (!task.isCompleted && steps++ < 2_500) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                delay(1)
            }
            check(task.isCompleted) { "Bounded worker lifecycle test did not complete" }
            task.await()
        } finally {
            scope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private class Child(private val automaticConnection: Boolean = true, private val acceptsBind: Boolean = true,
        private val sendsReady: Boolean = true) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        private var connection: ServiceConnection? = null
        private var component: ComponentName? = null
        var hellos = 0
        var requests = 0
        var binds = 0
        var unbinds = 0
        var closes = 0
        private var closeReply: Messenger? = null
        private var closeEpoch = 0L
        private val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                if (message.what == RustInferenceWorkerProtocol.HELLO) {
                    hellos++
                    if (sendsReady) message.replyTo.send(Message.obtain(null, RustInferenceWorkerProtocol.READY).apply {
                        data = Bundle().apply {
                            putInt("version", RustInferenceWorkerProtocol.VERSION)
                            putLong("epoch", message.data.getLong("epoch")); putLong("request", 0)
                            putString("endpoint", message.data.getString("endpoint"))
                            putBoolean("requiresProcessDeath", message.data.getBoolean("requireProcessDeath"))
                            putInt("pid", WorkerProcess.PID)
                        }
                    })
                }
                if (message.what == RustInferenceWorkerProtocol.GENERATE || message.what == RustInferenceWorkerProtocol.PREPARE) requests++
                if (message.what == RustInferenceWorkerProtocol.CLOSE) {
                    closes++
                    closeReply = message.replyTo
                    closeEpoch = message.data.getLong("epoch")
                }
            }
        })

        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            binds++
            this.connection = connection
            component = requireNotNull(intent.component)
            if (acceptsBind && automaticConnection) Handler(Looper.getMainLooper()).post { deliverConnection() }
            return acceptsBind
        }
        override fun unbindService(connection: ServiceConnection) { unbinds++ }

        fun beginBind(client: RustInferenceWorkerClient) {
            // Exercise the real binding setup without allocating native SharedMemory.
            client.javaClass.getDeclaredMethod("ensureBound").apply { isAccessible = true }.invoke(client)
        }
        fun connect(client: RustInferenceWorkerClient) {
            beginBind(client)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun deliverConnection() {
            requireNotNull(connection).onServiceConnected(requireNotNull(component), endpoint.binder)
        }
        fun loseConnection() { requireNotNull(connection).onServiceDisconnected(requireNotNull(component)) }
        fun nullBinding() { requireNotNull(connection).onNullBinding(requireNotNull(component)) }
        fun acknowledgeClosed() {
            requireNotNull(closeReply).send(Message.obtain(null, RustInferenceWorkerProtocol.CLOSED).apply {
                data = Bundle().apply {
                    putInt("version", RustInferenceWorkerProtocol.VERSION)
                    putLong("epoch", closeEpoch)
                    putLong("request", 0)
                    putBoolean("retired", true)
                }
            })
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun notifyBinderDeath(client: RustInferenceWorkerClient) {
            // Simulate the public death notification, without killing the host test VM.
            val death = client.javaClass.getDeclaredField("remoteDeath").apply { isAccessible = true }
                .get(client) as IBinder.DeathRecipient
            death.binderDied()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun experimentalClosedAcknowledgementCannotReplaceExactBinderDeath() = onMain {
        for (clientFactory in listOf<(Context) -> RustInferenceWorkerClient>(
            { RustInferenceWorkerClient.experimentTasker(it) }, { RustInferenceWorkerClient.experimentAnswer(it) })) {
            val child = Child()
            val client = clientFactory(child)
            child.connect(client)
            assertTrue(runCatching { client.closeAndProveProcessDeath() }.isFailure)
            child.acknowledgeClosed()
            assertTrue(runCatching { client.closeAndProveProcessDeath() }.isFailure)
            assertEquals(0, child.unbinds)
            child.notifyBinderDeath(client)
            client.closeAndProveProcessDeath()
            assertEquals(1, child.binds); assertEquals(1, child.unbinds)
        }
    }

    @Test fun neverBoundExperimentalEndpointsRetireWithoutStartingAnyProcess() = onMain {
        val child = Child()
        RustInferenceWorkerClient.experimentTasker(child).closeAndProveProcessDeath()
        RustInferenceWorkerClient.experimentAnswer(child).closeAndProveProcessDeath()
        assertEquals(0, child.binds); assertEquals(0, child.closes); assertEquals(0, child.unbinds)
    }

    @Test fun stopDuringAcceptedPendingBindWaitsForLateReadyAndActualDeath() = onMain {
        for (clientFactory in listOf<(Context) -> RustInferenceWorkerClient>(
            { RustInferenceWorkerClient.experimentTasker(it) }, { RustInferenceWorkerClient.experimentAnswer(it) })) {
            val child = Child(automaticConnection = false)
            val client = clientFactory(child)
            child.beginBind(client)
            val close = async(start = CoroutineStart.UNDISPATCHED) { client.closeAndProveProcessDeath() }
            assertFalse(close.isCompleted); assertEquals(0, child.unbinds)
            child.deliverConnection(); shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, child.hellos); assertTrue(child.closes > 0)
            assertFalse(close.isCompleted); assertEquals(0, child.requests)
            child.acknowledgeClosed()
            assertFalse(close.isCompleted); assertEquals(0, child.unbinds)
            child.notifyBinderDeath(client)
            close.await()
            assertEquals(1, child.unbinds)
            assertNotNull(client.debugProcessDeathReceipt())
        }
    }

    @Test fun pendingBindTimeoutKeepsTrackingAndLateReadyStillClosesWorker() = onMain {
        val child = Child(automaticConnection = false)
        val client = RustInferenceWorkerClient.experimentAnswer(child)
        child.beginBind(client)
        repeat(2) {
            assertTrue(runCatching { client.closeAndProveProcessDeath() }.isFailure)
            assertEquals(0, child.unbinds); assertEquals(0, child.closes)
            assertNull(client.debugProcessDeathReceipt())
        }
        child.deliverConnection(); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, child.hellos); assertTrue(child.closes > 0)
        child.notifyBinderDeath(client)
        client.closeAndProveProcessDeath()
        assertEquals(1, child.unbinds); assertEquals(0, child.requests)
    }

    @Test fun bindingLossAndNullBindingCannotRetireAnAcceptedPendingStart() = onMain {
        for (lose in listOf<(Child) -> Unit>({ it.loseConnection() }, { it.nullBinding() })) {
            val child = Child(automaticConnection = false)
            val client = RustInferenceWorkerClient.experimentTasker(child)
            child.beginBind(client); lose(child)
            assertTrue(runCatching { client.closeAndProveProcessDeath() }.isFailure)
            assertEquals(0, child.unbinds); assertNull(client.debugProcessDeathReceipt())
            child.deliverConnection(); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(child.closes > 0)
            child.notifyBinderDeath(client); client.closeAndProveProcessDeath()
            assertEquals(1, child.unbinds)
        }
    }

    @Test fun connectedWorkerWithoutAuthenticatedReadyCannotClaimPidRetirement() = onMain {
        val child = Child(sendsReady = false)
        val client = RustInferenceWorkerClient.experimentAnswer(child)
        child.connect(client)
        assertTrue(runCatching { client.closeAndProveProcessDeath() }.isFailure)
        assertEquals(0, child.closes); assertEquals(0, child.unbinds)
        child.notifyBinderDeath(client)
        assertTrue(runCatching { client.closeAndProveProcessDeath() }.isFailure)
        assertNull(client.debugProcessDeathReceipt())
    }

    @Test fun actualPidAbsenceRemainsRequiredAfterBinderDeath() = onMain {
        val child = Child()
        val client = RustInferenceWorkerClient.experimentTasker(child)
        child.connect(client)
        WorkerProcess.alive = true
        WorkerProcess.checks = 0
        try {
            val close = async(start = CoroutineStart.UNDISPATCHED) { client.closeAndProveProcessDeath() }
            shadowOf(Looper.getMainLooper()).idle()
            child.notifyBinderDeath(client)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(close.isCompleted); assertTrue(WorkerProcess.checks > 0)
            WorkerProcess.alive = false
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            close.await()
            assertTrue(requireNotNull(client.debugProcessDeathReceipt()).processAbsent)
        } finally { WorkerProcess.alive = false }
    }

    @Test fun explicitBindRefusalDoesNotManufactureAWorkerOrRequireDeath() = onMain {
        val child = Child(acceptsBind = false)
        val client = RustInferenceWorkerClient.experimentTasker(child)
        child.beginBind(client)
        client.closeAndProveProcessDeath()
        assertEquals(1, child.binds); assertEquals(0, child.hellos)
        assertEquals(0, child.closes); assertEquals(0, child.unbinds)
        assertNull(client.debugProcessDeathReceipt())
    }

    private class UnknownService : RustInferenceWorkerService()
    @Test fun endpointAuthorityAdmitsOnlyTwoExactPrivateServiceClasses() {
        val context = RuntimeEnvironment.getApplication() as Context
        assertEquals(RustInferenceWorkerEndpoint.ANSWER,
            RustInferenceWorkerEndpoint.forService(RustInferenceWorkerService::class.java))
        assertEquals(RustInferenceWorkerEndpoint.EXPERIMENT_TASKER,
            RustInferenceWorkerEndpoint.forService(RustInferenceTaskerService::class.java))
        assertNull(RustInferenceWorkerEndpoint.forService(UnknownService::class.java))
        assertEquals(ComponentName(context, RustInferenceTaskerService::class.java),
            RustInferenceWorkerEndpoint.EXPERIMENT_TASKER.component(context))
        assertEquals(":overlap_tasker", RustInferenceWorkerEndpoint.EXPERIMENT_TASKER.suffix)
        assertEquals(":inference", RustInferenceWorkerEndpoint.ANSWER.suffix)
    }
}
