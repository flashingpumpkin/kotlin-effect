package io.effectivelabs.effect

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RuntimePortsTest {
    @Test
    fun `the system clock's nano time moves forward`() = withRuntime { runtime ->
        val (first, second) = runtime.runValue(
            Effect.nanoTime().flatMap { first -> Effect.sync { Thread.sleep(1) }.andThen(Effect.nanoTime()).map { first to it } },
        )
        assertTrue(second > first, "nano time went from $first to $second")
    }

    @Test
    fun `the default runtime draws from the system random source`() = withRuntime { runtime ->
        assertEquals(5, runtime.runValue(Effect.random { it.nextBetween(5, 6) }))
    }

    @Test
    fun `a seeded random source draws the booleans of a java util Random with that seed`() {
        val expected = java.util.Random(7).let { source -> List(20) { source.nextBoolean() } }
        EffectRuntime.create(random = Random.seeded(7)).use { runtime ->
            assertEquals(expected, runtime.runValue(Effect.random { source -> List(20) { source.nextBoolean() } }))
        }
    }

    @Test
    fun `cancelling the future of runFuture interrupts the fiber and runs its finalizers`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val released = CountDownLatch(1)
        val future = runtime.runFuture(inside.reach().andThen(Effect.never).ensuring(Effect.sync { released.countDown() }))
        inside.awaitBlockedNow()
        future.cancel(true)
        assertTrue(released.await(5, TimeUnit.SECONDS))
    }
}
