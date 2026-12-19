package io.aimobix.vpn.engine.proton

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtonProbeProgressTest {

    @Test
    fun `completed endpoint is published while a slower peer is still pending`() = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlowProbe = CompletableDeferred<Int>()
        val fastPublished = CompletableDeferred<Int>()
        val published = mutableListOf<Pair<String, Int>>()

        val allProbes = async {
            runProtonProbesAsReady(
                targets = listOf("slow", "fast"),
                maxConcurrency = 2,
                probe = { endpoint ->
                    if (endpoint == "slow") {
                        slowStarted.complete(Unit)
                        releaseSlowProbe.await()
                    } else {
                        24
                    }
                },
                onResult = { endpoint, result ->
                    published += endpoint to result
                    if (endpoint == "fast") fastPublished.complete(result)
                },
            )
        }

        slowStarted.await()
        assertEquals(24, withTimeout(1_000L) { fastPublished.await() })
        assertEquals(listOf("fast" to 24), published)

        releaseSlowProbe.complete(180)
        assertEquals(listOf(180, 24), allProbes.await())
        assertEquals(listOf("fast" to 24, "slow" to 180), published)
    }
}
