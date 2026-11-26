package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class ScheduleCombinatorsTest {
    @Test
    fun `and takes the longer delay and pairs the outputs`() {
        val schedule = Schedule.spaced(100.milliseconds) and Schedule.fromDelays(listOf(50.milliseconds, 150.milliseconds, 20.milliseconds))
        val observed = observe(schedule, List(4) { it })
        assertEquals(listOf(100, 150, 100).map { it.milliseconds }, observed.delays)
        assertEquals(listOf(0 to 50.milliseconds, 1 to 150.milliseconds, 2 to 20.milliseconds), observed.outputs.take(3))
    }

    @Test
    fun `and stops as soon as either side stops`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurs(5) and Schedule.recurs(2)))
        assertEquals(Success(2 to 2), result)
        assertEquals(3, runs.get())

        val otherRuns = AtomicInteger()
        val flipped = runWith(FakeClock(), Effect.sync { otherRuns.incrementAndGet() }.repeat(Schedule.recurs(2) and Schedule.recurs(5)))
        assertEquals(Success(2 to 2), flipped)
        assertEquals(3, otherRuns.get())
    }

    @Test
    fun `or continues while either side continues and takes the shorter delay of those still continuing`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val schedule = Schedule.fromDelays(listOf(50.milliseconds, 150.milliseconds)) or (Schedule.spaced(100.milliseconds) and Schedule.recurs(3))
        runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(schedule)).successValue()
        assertEquals(listOf(50, 100, 100).map { it.milliseconds }, clock.delays)
        assertEquals(4, runs.get())
    }

    @Test
    fun `or keeps the finished side's last output`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurs(1) or Schedule.recurs(3)))
        assertEquals(Success(1 to 3), result)
        assertEquals(4, runs.get())
    }

    @Test
    fun `or uses the longer delay once the shorter side has finished`() {
        val clock = FakeClock()
        val schedule = Schedule.fromDelays(listOf(10.milliseconds)) or Schedule.fromDelays(listOf(200.milliseconds, 300.milliseconds))
        runWith(clock, Effect.unit.repeat(schedule)).successValue()
        assertEquals(listOf(10, 300).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `andThen runs the first schedule to completion and then the second`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val schedule = Schedule.fromDelays(listOf(10.milliseconds, 20.milliseconds)) andThen Schedule.fromDelays(listOf(30.milliseconds, 40.milliseconds))
        runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(schedule)).successValue()
        assertEquals(listOf(10, 20, 30, 40).map { it.milliseconds }, clock.delays)
        assertEquals(5, runs.get())
    }

    @Test
    fun `andThen advances the state of the second schedule`() {
        val schedule = Schedule.fromDelays(listOf(5.milliseconds)) andThen Schedule.exponential(100.milliseconds)
        val observed = observe(schedule, List(5) { it })
        assertEquals(listOf(5, 100, 200, 400).map { it.milliseconds }, observed.delays)
        assertEquals(listOf(5, 100, 200, 400, 800).map { it.milliseconds }, observed.outputs)
    }

    @Test
    fun `map transforms every output`() {
        val observed = observe(Schedule.forever.map { "#$it" }, List(3) { it })
        assertEquals(listOf("#0", "#1", "#2"), observed.outputs)
    }

    @Test
    fun `mapInput adapts the input before the schedule sees it`() {
        val schedule = Schedule.identity<Int>().mapInput { text: String -> text.length }
        val observed = observe(schedule, listOf("a", "bb", "ccc"))
        assertEquals(listOf(1, 2, 3), observed.outputs)
    }

    @Test
    fun `passthrough outputs the input and keeps the delays`() {
        val spaced: Schedule<String, Int> = Schedule.spaced(10.milliseconds)
        val observed = observe(spaced.passthrough(), listOf("a", "b", "c"))
        assertEquals(listOf("a", "b", "c"), observed.outputs)
        assertEquals(listOf(10, 10).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `whileInput stops at the first input that does not match`() {
        val runs = AtomicInteger()
        val schedule = Schedule.spaced(10.milliseconds).whileInput { n: Int -> n < 3 }
        val clock = FakeClock()
        val result = runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(schedule))
        assertEquals(Success(2), result)
        assertEquals(3, runs.get())
        assertEquals(listOf(10, 10).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `untilInput stops at the first input that matches`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.forever.untilInput { n: Int -> n == 3 }))
        assertEquals(Success(2), result)
        assertEquals(3, runs.get())
    }

    @Test
    fun `whileOutput stops at the first output that does not match`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.forever.whileOutput { it < 2 }))
        assertEquals(Success(2), result)
        assertEquals(3, runs.get())
    }

    @Test
    fun `untilOutput stops at the first output that matches`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.forever.untilOutput { it == 4 }))
        assertEquals(Success(4), result)
        assertEquals(5, runs.get())
    }

    @Test
    fun `addDelay adds a delay computed from the output`() {
        val observed = observe(Schedule.spaced(100.milliseconds).addDelay { (it * 10).milliseconds }, List(4) { it })
        assertEquals(listOf(100, 110, 120).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `modifyDelay replaces the delay using the output and the old delay`() {
        val observed = observe(Schedule.spaced(100.milliseconds).modifyDelay { n, delay -> delay * n + 1.milliseconds }, List(4) { it })
        assertEquals(listOf(1, 101, 201).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `delayed replaces each delay with a function of the old one`() {
        val observed = observe(Schedule.exponential(100.milliseconds).delayed { it + 5.milliseconds }, List(4) { it })
        assertEquals(listOf(105, 205, 405).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `jittered keeps every delay within 0_8 to 1_2 of the base delay`() {
        val base = listOf(100, 200, 400, 800, 1600, 3200, 6400, 12800).map { it.milliseconds }
        val observed = observe(Schedule.exponential(100.milliseconds).jittered(), List(base.size + 1) { it })
        assertEquals(base.size, observed.delays.size)
        observed.delays.zip(base).forEach { (delay, expected) ->
            assertTrue(delay >= expected * 0.8 && delay <= expected * 1.2, "$delay is outside 0.8 to 1.2 of $expected")
        }
        assertNotEquals(base, observed.delays)
        assertEquals(base.map { it.inWholeMilliseconds }, observed.outputs.take(base.size).map { it.inWholeMilliseconds })
    }

    @Test
    fun `jittered is reproducible for a fixed seed and differs for another seed`() {
        val schedule = Schedule.spaced(1000.milliseconds).jittered()
        val first = observe(schedule, List(6) { it }, seed = 42).delays
        val second = observe(schedule, List(6) { it }, seed = 42).delays
        val other = observe(schedule, List(6) { it }, seed = 7).delays
        assertEquals(first, second)
        assertNotEquals(first, other)
    }

    @Test
    fun `upTo stops once the duration has elapsed since the first step`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val result = runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(Schedule.spaced(100.milliseconds).upTo(250.milliseconds)))
        assertEquals(Success(3), result)
        assertEquals(4, runs.get())
        assertEquals(List(3) { 100.milliseconds }, clock.delays)
    }

    @Test
    fun `collectAllOutputs collects the outputs of every recurrence`() {
        val result = runWith(FakeClock(), Effect.unit.repeat(Schedule.recurs(3).collectAllOutputs()))
        assertEquals(Success(listOf(0, 1, 2)), result)
    }

    @Test
    fun `collectAllOutputs over an input driven schedule collects the inputs it recurred on`() {
        val runs = AtomicInteger()
        val schedule = Schedule.recurWhile<Int> { it < 4 }.collectAllOutputs()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(schedule))
        assertEquals(Success(listOf(1, 2, 3)), result)
    }

    @Test
    fun `resetAfter starts the schedule again once the duration has elapsed since it last started`() {
        val observed = observe(Schedule.exponential(10.milliseconds).resetAfter(25.milliseconds), List(7) { it })
        assertEquals(listOf(10, 20, 10, 20, 10, 20).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `resetAfter keeps the state while less than the duration has elapsed`() {
        val observed = observe(Schedule.exponential(10.milliseconds).resetAfter(1000.milliseconds), List(5) { it })
        assertEquals(listOf(10, 20, 40, 80).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `a schedule value starts from its initial state on every run`() {
        val schedule = Schedule.exponential(100.milliseconds) and Schedule.recurs(3)
        val first = FakeClock()
        val second = FakeClock()
        assertEquals(Success(800.milliseconds to 3), runWith(first, Effect.unit.repeat(schedule)))
        assertEquals(Success(800.milliseconds to 3), runWith(second, Effect.unit.repeat(schedule)))
        assertEquals(listOf(100, 200, 400).map { it.milliseconds }, first.delays)
        assertEquals(first.delays, second.delays)
    }

    @Test
    fun `a schedule value runs concurrently from two fibers without sharing state`() {
        val schedule = Schedule.unfold(0) { it + 1 } and Schedule.recurs(50)
        val result = runWith(FakeClock(), Effect.forEach(1..2, Concurrency.Unbounded) { Effect.yieldNow.repeat(schedule) })
        assertEquals(Success(List(2) { 50 to 50 }), result)
    }

    @Test
    fun `a stateful schedule value gives the same delays when run twice concurrently`() {
        val schedule = Schedule.fibonacci(10.milliseconds) and Schedule.recurs(5)
        val result = runWith(FakeClock(), Effect.forEach(1..2, Concurrency.Unbounded) { Effect.yieldNow.repeat(schedule) })
        assertEquals(Success(List(2) { 80.milliseconds to 5 }), result)
    }

    @Test
    fun `fromDelays with no delays never recurs`() {
        val runs = AtomicInteger()
        val clock = FakeClock()
        runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(Schedule.fromDelays(emptyList<Duration>()))).successValue()
        assertEquals(1, runs.get())
        assertEquals(emptyList(), clock.delays)
    }
}
