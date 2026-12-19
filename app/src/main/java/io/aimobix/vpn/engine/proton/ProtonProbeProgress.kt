package io.aimobix.vpn.engine.proton

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Runs independent endpoint probes with a bounded number of workers and reports each result
 * from its worker as soon as that endpoint finishes. The final list remains in input order;
 * callers that maintain live UI state should merge results in [onResult] as they arrive.
 */
internal suspend fun <T, R> runProtonProbesAsReady(
    targets: List<T>,
    maxConcurrency: Int = 20,
    probe: suspend (T) -> R,
    onResult: suspend (T, R) -> Unit,
): List<R> {
    require(maxConcurrency > 0) { "maxConcurrency must be positive" }
    if (targets.isEmpty()) return emptyList()

    return coroutineScope {
        val permits = Semaphore(maxConcurrency)
        targets.map { target ->
            async {
                permits.withPermit {
                    val result = probe(target)
                    onResult(target, result)
                    result
                }
            }
        }.awaitAll()
    }
}
