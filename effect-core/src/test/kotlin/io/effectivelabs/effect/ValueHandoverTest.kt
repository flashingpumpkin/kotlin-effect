package io.effectivelabs.effect

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ValueHandoverTest {
    @Test
    fun `a value computed inside restore reaches the rest of the mask when the fiber is interrupted meanwhile`() {
        val runtime = EffectRuntime.create()
        val computing = CountDownLatch(1)
        val finish = AtomicBoolean(false)
        val received = AtomicInteger()
        val acquireThenRecord = Effect.uninterruptibleMask { restore ->
            restore(Effect.sync { computing.countDown(); while (!finish.get()) Thread.onSpinWait(); 42 })
                .flatMap { value -> Effect.sync { received.set(value) } }
        }
        val exit = runtime.runExit(
            effect<Exit<Unit, Nothing>, Nothing> {
                val fiber = acquireThenRecord.fork().bind()
                Effect.sync { computing.await() }.bind()
                fiber.interruptFork().bind()
                Effect.sync { finish.set(true) }.bind()
                fiber.await().bind()
            },
        )
        val inner = assertIs<Exit.Success<Exit<Unit, Nothing>>>(exit).value
        assertEquals(42, received.get())
        assertTrue(assertIs<Exit.Failure<Nothing>>(inner).cause.hasInterruptsOnly())
    }
}
