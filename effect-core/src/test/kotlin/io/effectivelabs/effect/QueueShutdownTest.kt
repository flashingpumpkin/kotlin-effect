package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class QueueShutdownTest {
    @Test
    fun `a take after shutdown ends in an interruption that catchCause recovers and leaves the caller thread clear`() = withRuntime { runtime ->
        val program = effect {
            val queue = Queue.bounded<Int>(1).bind()
            queue.shutdown().bind()
            queue.take().catchCause { Effect.success(-1) }.bind()
        }
        assertEquals(Success(-1), runtime.runSync(program))
        assertFalse(Thread.interrupted())
    }

    @Test
    fun `an offer to a full bounded queue after shutdown ends in an interruption that catchCause recovers`() = withRuntime { runtime ->
        val program = effect {
            val queue = Queue.bounded<Int>(1).bind()
            queue.offer(1).bind()
            queue.shutdown().bind()
            queue.offer(2).catchCause { Effect.success(false) }.bind()
        }
        assertEquals(Success(false), runtime.runSync(program))
        assertFalse(Thread.interrupted())
    }
}
