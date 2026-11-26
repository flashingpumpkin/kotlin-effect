package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertNotNull

class ReviewQueueTest {
    @Test
    fun `shutdown ends a take that waits inside the acquire of acquireUseRelease`() {
        val runtime = EffectRuntime.create()
        val queue = runtime.runValue(Queue.bounded<Int>(1))
        val inside = Checkpoint()
        val taker = runtime.runFork(Effect.acquireUseRelease(inside.reach().andThen(queue.take()), { Effect.success(it) }, { Effect.unit }))
        inside.awaitBlockedNow()
        runtime.runValue(queue.shutdown())
        val exit = runtime.exitWithin(taker)
        assertNotNull(exit, "the taker still waits on a queue that was shut down")
        assertInterrupted(exit)
        runtime.close()
    }
}
