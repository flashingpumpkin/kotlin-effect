package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

class SemaphoreFairnessTest {
    @Test
    fun `a small request that arrives after a large one waits its turn even when a permit is free`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(1))
        val log = CopyOnWriteArrayList<String>()
        val large = probe.fork(semaphore.take(2).andThen(Effect.sync { log.add("large") }))
        probe.awaitSuspended(large)
        val small = probe.fork(semaphore.take(1).andThen(Effect.sync { log.add("small") }))
        probe.awaitSuspended(small)

        probe.value(semaphore.release(1))
        succeeded(probe.exitOf(large))
        probe.value(semaphore.release(1))
        succeeded(probe.exitOf(small))
        assertEquals(listOf("large", "small"), log.toList())
    }
}
