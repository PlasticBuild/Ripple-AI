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
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** Exercises the real client/Handler close path without loading JNI or a model. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RustInferenceWorkerLifecycleTest {
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val task = scope.async(start = CoroutineStart.UNDISPATCHED, block = block)
            var steps = 0
            while (!task.isCompleted && steps++ < 1_000) {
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

    private class Child : ContextWrapper(RuntimeEnvironment.getApplication()) {
        var binds = 0
        var unbinds = 0
        var closes = 0
        private var closeReply: Messenger? = null
        private var closeEpoch = 0L
        private val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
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
            Handler(Looper.getMainLooper()).post {
                connection.onServiceConnected(requireNotNull(intent.component), endpoint.binder)
            }
            return true
        }
        override fun unbindService(connection: ServiceConnection) { unbinds++ }

        fun connect(client: RustInferenceWorkerClient) {
            // Invoke only binding setup: generate would allocate native SharedMemory.
            client.javaClass.getDeclaredMethod("ensureBound").apply { isAccessible = true }.invoke(client)
            shadowOf(Looper.getMainLooper()).idle()
        }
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

    @Test fun repeatedCloseFailureNeverBecomesProofAndLateClosedAcknowledgementRetires() = onMain {
        val child = Child()
        val client = RustInferenceWorkerClient(child)
        child.connect(client)
        repeat(2) {
            assertTrue(runCatching { client.closeAndJoin() }.exceptionOrNull() is IllegalStateException)
            assertEquals(0, child.unbinds)
            assertFalse(client.reusable())
        }
        assertEquals(2, child.closes)
        child.acknowledgeClosed()
        client.closeAndJoin()
        assertEquals(1, child.unbinds)
        client.closeAndJoin() // Proof stays valid; neither a new bind nor an unproved close is needed.
        assertEquals(1, child.binds)
        assertEquals(1, child.unbinds)
    }

    @Test fun failedCloseKeepsDeathRecipientUntilActualDeathNotification() = onMain {
        val child = Child()
        val client = RustInferenceWorkerClient(child)
        child.connect(client)
        assertTrue(runCatching { client.closeAndJoin() }.isFailure)
        assertEquals(0, child.unbinds)
        child.notifyBinderDeath(client)
        client.closeAndJoin()
        assertEquals(1, child.unbinds)
        assertFalse(client.reusable())
    }

    @Test fun neverConnectedClientCanCloseWithoutClaimingChildAcknowledgement() = onMain {
        val child = Child()
        val client = RustInferenceWorkerClient(child)
        client.closeAndJoin()
        client.closeAndJoin()
        assertEquals(0, child.binds)
        assertEquals(0, child.closes)
        assertEquals(0, child.unbinds)
        assertFalse(client.canStart())
    }
}
