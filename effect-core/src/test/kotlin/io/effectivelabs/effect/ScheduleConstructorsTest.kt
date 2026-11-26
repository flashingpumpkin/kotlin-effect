package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

class ScheduleConstructorsTest {
    @Test
    fun `forever recurs with no delay and counts from zero`() {
        val observed = observe(Schedule.forever, List(5) { it })
        assertEquals(List(4) { Duration.ZERO }, observed.delays)
        assertEquals(listOf(0, 1, 2, 3, 4), observed.outputs)
    }

    @Test
    fun `once allows exactly one recurrence so repeat runs twice`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val result = runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(Schedule.once))
        assertEquals(Success(1), result)
        assertEquals(2, runs.get())
        assertEquals(listOf(Duration.ZERO), clock.delays)
    }

    @Test
    fun `recurs n runs a repeated effect n plus one times with no delay and outputs the count`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val result = runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurs(3)))
        assertEquals(Success(3), result)
        assertEquals(4, runs.get())
        assertEquals(List(3) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `recurs n allows at most n retries`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val failing: Effect<Int, String> = Effect.defer { Effect.fail("attempt ${attempts.incrementAndGet()}") }
        assertEquals(Failure("attempt 4"), runWith(clock, failing.retry(Schedule.recurs(3))))
        assertEquals(4, attempts.get())
        assertEquals(3, clock.delays.size)
    }

    @Test
    fun `recurs zero runs once under repeat and never retries`() {
        val repeats = AtomicInteger()
        assertEquals(Success(0), runWith(FakeClock(), Effect.sync { repeats.incrementAndGet() }.repeat(Schedule.recurs(0))))
        assertEquals(1, repeats.get())

        val attempts = AtomicInteger()
        val failing: Effect<Int, String> = Effect.defer { attempts.incrementAndGet(); Effect.fail("no") }
        val clock = FakeClock()
        assertEquals(Failure("no"), runWith(clock, failing.retry(Schedule.recurs(0))))
        assertEquals(1, attempts.get())
        assertEquals(emptyList(), clock.delays)
    }

    @Test
    fun `recurs rejects a negative count`() {
        assertFailsWith<IllegalArgumentException> { Schedule.recurs(-1) }
    }

    @Test
    fun `spaced delays every recurrence by the interval and counts from zero`() {
        val observed = observe(Schedule.spaced(100.milliseconds), List(4) { it })
        assertEquals(List(3) { 100.milliseconds }, observed.delays)
        assertEquals(listOf(0, 1, 2, 3), observed.outputs)
    }

    @Test
    fun `fixed keeps a wall clock cadence when each run takes time`() {
        val clock = FakeClock()
        val start = clock.instant()
        val starts = mutableListOf<Instant>()
        val run = Effect.sync { starts.add(clock.instant()); clock.advance(30.milliseconds) }
        val result = runWith(clock, run.repeat(Schedule.fixed(100.milliseconds) and Schedule.recurs(3)))
        assertEquals(Success(3 to 3), result)
        assertEquals(listOf(100.milliseconds, 70.milliseconds, 70.milliseconds), clock.delays)
        assertEquals(listOf(0L, 130L, 230L, 330L), starts.map { java.time.Duration.between(start, it).toMillis() })
    }

    @Test
    fun `fixed runs at once after an overrun and does not replay missed slots`() {
        val clock = FakeClock()
        val runTimes = listOf(0.milliseconds, 250.milliseconds, 10.milliseconds, 10.milliseconds, 10.milliseconds)
        val runs = AtomicInteger()
        val run = Effect.sync { clock.advance(runTimes[runs.getAndIncrement()]) }
        runWith(clock, run.repeat(Schedule.fixed(100.milliseconds) and Schedule.recurs(4))).successValue()
        assertEquals(listOf(100.milliseconds, Duration.ZERO, 40.milliseconds, 90.milliseconds), clock.delays)
    }

    @Test
    fun `exponential starts at the base and doubles by default`() {
        val observed = observe(Schedule.exponential(100.milliseconds), List(5) { it })
        assertEquals(listOf(100, 200, 400, 800).map { it.milliseconds }, observed.delays)
        assertEquals(listOf(100, 200, 400, 800, 1600).map { it.milliseconds }, observed.outputs)
    }

    @Test
    fun `exponential multiplies by the given factor`() {
        val observed = observe(Schedule.exponential(100.milliseconds, factor = 3.0), List(4) { it })
        assertEquals(listOf(100, 300, 900).map { it.milliseconds }, observed.delays)
    }

    @Test
    fun `fibonacci delays follow the fibonacci sequence`() {
        val observed = observe(Schedule.fibonacci(10.milliseconds), List(7) { it })
        assertEquals(listOf(10, 10, 20, 30, 50, 80).map { it.milliseconds }, observed.delays)
        assertEquals(listOf(10, 10, 20, 30, 50, 80, 130).map { it.milliseconds }, observed.outputs)
    }

    @Test
    fun `linear grows the delay by the base each time`() {
        val observed = observe(Schedule.linear(10.milliseconds), List(5) { it })
        assertEquals(listOf(10, 20, 30, 40).map { it.milliseconds }, observed.delays)
        assertEquals(listOf(10, 20, 30, 40, 50).map { it.milliseconds }, observed.outputs)
    }

    @Test
    fun `fromDelays recurs once per listed delay in order and then stops`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val delays = listOf(10.milliseconds, 30.milliseconds, 20.milliseconds)
        runWith(clock, Effect.sync { runs.incrementAndGet() }.repeat(Schedule.fromDelays(delays))).successValue()
        assertEquals(delays, clock.delays)
        assertEquals(4, runs.get())
    }

    @Test
    fun `elapsed outputs the time since the first step and never delays`() {
        val clock = FakeClock()
        val outputs = mutableListOf<Duration>()
        val run = Effect.sync { clock.advance(10.milliseconds) }
        runWith(clock, run.repeat(Schedule.elapsed.map { outputs.add(it); it } and Schedule.recurs(3))).successValue()
        assertEquals(listOf(0, 10, 20, 30).map { it.milliseconds }, outputs)
        assertEquals(List(3) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `during recurs until the duration has elapsed since the first step`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val run = Effect.sync { runs.incrementAndGet(); clock.advance(100.milliseconds) }
        val result = runWith(clock, run.repeat(Schedule.during(250.milliseconds)))
        assertEquals(Success(300.milliseconds), result)
        assertEquals(4, runs.get())
        assertEquals(List(3) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `identity outputs its input and recurs forever without delay`() {
        val observed = observe(Schedule.identity<String>(), listOf("a", "b", "c", "d"))
        assertEquals(listOf("a", "b", "c", "d"), observed.outputs)
        assertEquals(List(3) { Duration.ZERO }, observed.delays)
    }

    @Test
    fun `recurWhile recurs while the input matches and outputs the input`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurWhile<Int> { it < 3 }))
        assertEquals(Success(3), result)
        assertEquals(3, runs.get())
    }

    @Test
    fun `recurUntil recurs until the input matches and outputs the input`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurUntil<Int> { it == 4 }))
        assertEquals(Success(4), result)
        assertEquals(4, runs.get())
    }

    @Test
    fun `unfold outputs the state and then advances it`() {
        val observed = observe(Schedule.unfold(1) { it * 2 }, List(5) { it })
        assertEquals(listOf(1, 2, 4, 8, 16), observed.outputs)
        assertEquals(List(4) { Duration.ZERO }, observed.delays)
    }

    @Test
    fun `the fake clock moves by exactly the delays the schedule produced`() {
        val clock = FakeClock()
        val start = clock.instant()
        runWith(clock, Effect.unit.repeat(Schedule.exponential(100.milliseconds) and Schedule.recurs(3))).successValue()
        assertEquals(start.plus(700.milliseconds.toJavaDuration()), clock.instant())
    }
}
