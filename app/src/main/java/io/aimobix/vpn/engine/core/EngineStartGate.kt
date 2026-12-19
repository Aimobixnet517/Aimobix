package io.aimobix.vpn.engine.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
            var timedOut = false
            val timer = launch {
                delay(timeoutMs)
                timedOut = publishIfCurrent(onDeadline)
            }
            try {
                withContext(ioDispatcher) { nativeCall() }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                timer.cancel()
            }
            if (timedOut) {
                throw IllegalStateException("Connection attempt exceeded ${timeoutMs / 1000}s deadline")
            }
        }
    }
}
