package io.aimobix.vpn.engine.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Runs [block] so that a native call which never returns cannot hold the caller. False on timeout. */
suspend fun runAbandonable(timeoutMs: Long, block: suspend () -> Unit): Boolean {
    val call = CoroutineScope(Dispatchers.IO + SupervisorJob()).async { block() }
    return withTimeoutOrNull(timeoutMs) { call.await(); true } ?: false
}

private const val ABANDON_GRACE_MS = 5_000L

/**
 * Concurrency & deadline gate for VPN engine lifecycle transitions.
 * Guarantees:
 *  - Duplicate rapid taps cannot start two overlapping tunnels.
 *  - Stop immediately cancels an in-flight start and increments [stopEpoch] so a late JNI
 *    return can never overwrite UI state back to Connected.
 *  - Blocking native calls run under a hard deadline so the Connect button never hangs silently.
 */
class EngineStartGate(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private val opMutex = Mutex()
    private var currentJob: Job? = null
    private var activeStops: Int = 0
    private var stopEpoch: Long = 0L

    enum class DeclineReason {
        BUSY,
        STOPPING,
    }

    suspend fun runStart(
        waitForPrevious: Boolean = false,
        onAdmitCheck: () -> Unit = {},
        onDeclined: (DeclineReason) -> Unit = {},
        work: suspend (Session) -> Unit,
    ): Boolean = coroutineScope {
        val callerJob = coroutineContext.job
        val admittedEpoch = synchronized(lock) {
            if (activeStops > 0) {
                onAdmitCheck()
                onDeclined(DeclineReason.STOPPING)
                return@coroutineScope false
            }
            stopEpoch
        }

        if (waitForPrevious) opMutex.lock()
        var holdingLock = waitForPrevious

        try {
            synchronized(lock) {
                onAdmitCheck()
                if (activeStops > 0 || admittedEpoch != stopEpoch) {
                    onDeclined(DeclineReason.STOPPING)
                    return@coroutineScope false
                }
                if (!waitForPrevious) {
                    holdingLock = opMutex.tryLock()
                    if (!holdingLock) {
                        onDeclined(DeclineReason.BUSY)
                        return@coroutineScope false
                    }
                }
                currentJob = callerJob
            }
            callerJob.ensureActive()
            work(Session(callerJob, admittedEpoch))
            true
        } finally {
            synchronized(lock) {
                if (holdingLock) {
                    if (currentJob === callerJob) currentJob = null
                    opMutex.unlock()
                }
            }
        }
    }

    suspend fun runStop(
        onMarkStopping: () -> Unit = {},
        teardown: suspend () -> Unit,
    ) = withContext(NonCancellable) {
        synchronized(lock) {
            activeStops++
            stopEpoch++
            currentJob?.cancel()
        }
        try {
            onMarkStopping()
            opMutex.withLock {
                teardown()
            }
        } finally {
            synchronized(lock) {
                activeStops--
            }
        }
    }

    inner class Session internal constructor(
        private val job: Job,
        private val epoch: Long,
    ) {
        fun isCurrent(): Boolean = synchronized(lock) {
            job.isActive && activeStops == 0 && epoch == stopEpoch
        }

        /** Publishes state only if this attempt was neither cancelled nor superseded by Stop. */
        fun publishIfCurrent(action: () -> Unit): Boolean = synchronized(lock) {
            if (job.isActive && activeStops == 0 && epoch == stopEpoch) {
                action()
                true
            } else {
                false
            }
        }

        /**
         * Executes a potentially blocking native connect call with an independent deadline timer.
         * If the timer fires before native returns, [onDeadline] is invoked immediately so the UI
         * surfaces a real timeout error instead of hanging indefinitely.
         */
        suspend fun executeWithDeadline(
            timeoutMs: Long,
            onDeadline: () -> Unit,
            nativeCall: suspend () -> Unit,
        ) = coroutineScope {
            // Not a child of this coroutine: a native call that never returns must not keep the
            // gate locked, or Disconnect and every later method would wait on it forever.
            val call = CoroutineScope(ioDispatcher + SupervisorJob()).async { nativeCall() }
            suspend fun abandon() = withContext(NonCancellable) {
                call.cancel()
                withTimeoutOrNull(ABANDON_GRACE_MS) { call.join() }
            }
            val done = try {
                withTimeoutOrNull(timeoutMs) { call.await(); true }
            } catch (ce: CancellationException) {
                abandon()
                throw ce
            }
            if (done == null) {
                publishIfCurrent(onDeadline)
                abandon()
                throw IllegalStateException("Connection attempt exceeded ${timeoutMs / 1000}s deadline")
            }
        }
    }
}
