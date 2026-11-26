package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class ScheduleStateBoundaryTest {
    @Test
    fun `resetAfter starts again when exactly its duration has passed`() {
        val clock = FakeClock()
        val schedule = Schedule.exponential(10.milliseconds).resetAfter(30.milliseconds) and Schedule.recurs(3)
        runWith(clock, Effect.unit.repeat(schedule)).successValue()
        assertEquals(listOf(10.milliseconds, 20.milliseconds, 10.milliseconds), clock.delays)
    }

    @Test
    fun `collectAllOutputs emits what was collected before the current step when another schedule ends the run`() {
        val schedule = Schedule.forever.collectAllOutputs() and Schedule.recurs(2)
        val output = runWith(FakeClock(), Effect.unit.repeat(schedule)).successValue()
        assertEquals(Pair(listOf(0, 1), 2), output)
    }
}
