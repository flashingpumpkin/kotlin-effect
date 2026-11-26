package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class FixedScheduleBoundaryTest {
    @Test
    fun `fixed waits a full interval after a run that took exactly one interval, as Effect TS and ZIO do`() {
        val clock = FakeClock()
        val runTimes = listOf(0.milliseconds, 100.milliseconds, 0.milliseconds, 0.milliseconds)
        val runs = AtomicInteger()
        val run = Effect.sync { clock.advance(runTimes[runs.getAndIncrement()]) }
        runWith(clock, run.repeat(Schedule.fixed(100.milliseconds) and Schedule.recurs(3))).successValue()
        assertEquals(listOf(100.milliseconds, 100.milliseconds, 100.milliseconds), clock.delays)
    }
}
