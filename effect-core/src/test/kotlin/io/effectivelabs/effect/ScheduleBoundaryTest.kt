package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class ScheduleBoundaryTest {
    @Test
    fun `during stops at the step where exactly the duration has elapsed`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(Schedule.spaced(50.milliseconds) and Schedule.during(100.milliseconds)))
            .successValue()
        assertEquals(3, runs.get())
        assertEquals(listOf(50.milliseconds, 50.milliseconds), clock.delays)
    }
}
