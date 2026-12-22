package io.aimobix.vpn.engine.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineStartGateInitializationTest {
    @Test fun stopCancelsPendingInitializationBeforeEngineStarts() = runBlocking {
        val gate = EngineStartGate()
        val entered = CompletableDeferred<Unit>()
        val initialization = CompletableDeferred<Unit>()
        var started = false
        val start = launch {
            gate.runStart {
                entered.complete(Unit)
                initialization.await()
                started = true
            }
        }
        withTimeout(2_000) { entered.await() }
        val stop = async { gate.runStop { } }
        withTimeout(2_000) { stop.await(); start.join() }
        assertFalse(started)
        assertFalse(initialization.isCancelled)
        initialization.complete(Unit)
        assertTrue(initialization.isCompleted)
    }
}
