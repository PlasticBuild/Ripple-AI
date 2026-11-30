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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual client Handler/Binder-death path; no SharedMemory, native library or model. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RustInferenceWorkerProofTest {
    private class Child : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val cancelReasons = ArrayList<Int>()
        val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                if (message.what == RustInferenceWorkerProtocol.CANCEL)
                    cancelReasons += message.data.getInt("reason", RustInferenceWorkerProtocol.CANCELLED)
            }
        })
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            Handler(Looper.getMainLooper()).post {
                connection.onServiceConnected(requireNotNull(intent.component), endpoint.binder)
            }
            return true
        }
        override fun unbindService(connection: ServiceConnection) = Unit
    }

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    private class Fixture {
        val child = Child()
        val client = RustInferenceWorkerClient(child)
        private val id = 101L
        private val token = 11L
        val call: Any
        val retired: CompletableDeferred<*>
        val result: CompletableDeferred<*>
        init {
            client.javaClass.getDeclaredMethod("ensureBound").apply { isAccessible = true }.invoke(client)
            shadowOf(Looper.getMainLooper()).idle()
            val ownerClass = client.javaClass.declaredClasses.single { it.simpleName == "RequestOwner" }
            val owner = ownerClass.declaredConstructors.single().apply { isAccessible = true }.newInstance(token)
            val callClass = client.javaClass.declaredClasses.single { it.simpleName == "Call" }
            val delta: (Int, String) -> Unit = { _, _ -> }
            call = callClass.declaredConstructors.single().apply { isAccessible = true }.newInstance(id, owner, delta, null, false)
            client.javaClass.getDeclaredField("active").apply { isAccessible = true }.set(client, call)
            retired = callClass.getDeclaredField("retired").apply { isAccessible = true }.get(call) as CompletableDeferred<*>
            result = callClass.getDeclaredField("result").apply { isAccessible = true }.get(call) as CompletableDeferred<*>
        }
    }

    private fun terminal(f: Fixture, code: Int, retired: Boolean = true, request: Long = 101L, staleEpoch: Boolean = false) {
        val epoch = field(f.client, "epoch") as Long
        (field(f.client, "reply") as Messenger).send(Message.obtain(null, RustInferenceWorkerProtocol.TERMINAL).apply {
            data = Bundle().apply {
                putInt("version", RustInferenceWorkerProtocol.VERSION)
                putLong("epoch", if (staleEpoch) epoch + 1 else epoch)
                putLong("request", request)
                putInt("code", code)
                putBoolean("retired", retired)
            }
        })
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun matchedRetiredTerminalCarriesWireAndOwnerCorrelation() = runBlocking {
        val f = Fixture()
        terminal(f, RustInferenceWorkerProtocol.TIMEOUT)
        val failure = runCatching { f.result.await() }.exceptionOrNull() as RustInferenceWorkerFailure
        assertEquals(101L, failure.wireRequestId)
        assertEquals(11L, failure.ownerToken)
        assertEquals(RustInferenceFailureKind.DEADLINE, failure.kind)
        assertEquals(RustInferenceRetirementProof.TERMINAL, failure.retirementProof)
        assertTrue(f.retired.isCompleted)
    }

    @Test fun wrongEpochWrongRequestAndFalseRetiredCannotSupplyJoinProof() {
        val f = Fixture()
        terminal(f, RustInferenceWorkerProtocol.TIMEOUT, staleEpoch = true)
        terminal(f, RustInferenceWorkerProtocol.TIMEOUT, request = 102)
        assertFalse(f.result.isCompleted)
        assertFalse(f.retired.isCompleted)
        terminal(f, RustInferenceWorkerProtocol.TIMEOUT, retired = false)
        assertFalse(f.result.isCompleted)
        assertFalse(f.retired.isCompleted)
        assertNull(field(f.call, "retirementProof"))
        assertEquals(listOf(RustInferenceWorkerProtocol.CANCELLED), f.child.cancelReasons)
    }

    @Test fun actualDeathRecipientSuppliesProofButConnectionLossDoesNot() = runBlocking {
        val lost = Fixture()
        lost.client.javaClass.getDeclaredMethod("connectionLost").apply { isAccessible = true }.invoke(lost.client)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(lost.retired.isCompleted)
        assertFalse(lost.result.isCompleted)
        assertNull(field(lost.call, "retirementProof"))
        val died = Fixture()
        (field(died.client, "remoteDeath") as IBinder.DeathRecipient).binderDied()
        shadowOf(Looper.getMainLooper()).idle()
        val failure = runCatching { died.result.await() }.exceptionOrNull() as RustInferenceWorkerFailure
        assertEquals(RustInferenceFailureKind.INFERENCE_FAILURE, failure.kind)
        assertEquals(RustInferenceRetirementProof.BINDER_DEATH, failure.retirementProof)
        assertTrue(died.retired.isCompleted)
    }

    @Test fun ownerCancellationCannotBePromotedByLaterTimeoutOrDeath() = runBlocking {
        for (death in listOf(false, true)) {
            val f = Fixture()
            f.client.cancelRequest(11)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(RustInferenceWorkerProtocol.CANCELLED), f.child.cancelReasons)
            if (death) {
                (field(f.client, "remoteDeath") as IBinder.DeathRecipient).binderDied()
                shadowOf(Looper.getMainLooper()).idle()
            } else terminal(f, RustInferenceWorkerProtocol.TIMEOUT)
            val failure = runCatching { f.result.await() }.exceptionOrNull() as RustInferenceWorkerFailure
            assertEquals(RustInferenceFailureKind.CANCELLED, failure.kind)
            assertFalse(LocalInferenceFailure.fromWorker(failure, 11, 7).hasJoinedRecoverableFailure)
        }
    }
}
