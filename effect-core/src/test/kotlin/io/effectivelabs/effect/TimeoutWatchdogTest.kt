package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private class CountingClock : Clock {
    val sleeping = AtomicInteger()

    override fun instant(): Instant = Instant.EPOCH

    override fun nanoTime(): Long = 0L

    override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.callback { _ ->
        sleeping.incrementAndGet()
        Effect.sync { sleeping.decrementAndGet() }
    }
}

class TimeoutWatchdogTest {
    @Test
    fun `a timeout that is beaten stops its watchdog before it returns`() {
        val clock = CountingClock()
        val runtime = EffectRuntime.create(clock = clock)
        val finishesOnceTheWatchdogSleeps = Effect.sync { while (clock.sleeping.get() == 0) Thread.onSpinWait(); 1 }
        val sleepersAfterwards = runtime.runSync(
            effect<Int, String> {
                finishesOnceTheWatchdogSleeps.timeout(1.hours) { "late" }.bind()
                clock.sleeping.get()
            },
        )
        assertEquals(Success(0), sleepersAfterwards)
    }
}
