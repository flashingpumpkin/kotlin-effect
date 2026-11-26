package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class RepeatTest {
    @Test
    fun `runs the effect once before consulting the schedule`() {
        val clock = FakeClock()
        val start = clock.instant()
        val starts = CopyOnWriteArrayList<Instant>()
        val runs = Effect.sync { starts.add(clock.instant()) }
        runWith(clock, runs.repeat(Schedule.spaced(100.milliseconds) and Schedule.recurs(2))).successValue()
        assertEquals(listOf(0L, 100L, 200L), starts.map { java.time.Duration.between(start, it).toMillis() })
    }

    @Test
    fun `feeds nothing to the schedule before the first run`() {
        val seen = CopyOnWriteArrayList<Int>()
        val runs = AtomicInteger()
        val schedule = Schedule.identity<Int>().mapInput { value: Int -> seen.add(value); value } and Schedule.recurs(2)
        runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(schedule)).successValue()
        assertEquals(listOf(1, 2, 3), seen.toList())
    }

    @Test
    fun `returns the schedule's final output and not the effect's value`() {
        assertEquals(Success(2), runWith(FakeClock(), Effect.success("value").repeat(Schedule.recurs(2))))
    }

    @Test
    fun `stops at the first failure and returns it`() {
        val runs = AtomicInteger()
        val program: Effect<Int, String> = Effect.defer {
            val run = runs.incrementAndGet()
            if (run == 3) Effect.fail("boom on $run") else Effect.success(run)
        }
        assertEquals(Failure("boom on 3"), runWith(FakeClock(), program.repeat(Schedule.recurs(10))))
        assertEquals(3, runs.get())
    }

    @Test
    fun `feeds each value to the schedule as its input`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() * 10 }.repeat(Schedule.identity<Int>() and Schedule.recurs(2)))
        assertEquals(Success(30 to 2), result)
    }

    @Test
    fun `repeatWhile without a schedule repeats at once and returns the last value`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        assertEquals(Success(3), runWith(clock, Effect.sync { runs.incrementAndGet() }.repeatWhile { it < 3 }))
        assertEquals(3, runs.get())
        assertEquals(List(2) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `repeatWhile with a schedule spaces the runs by the schedule's delay`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val result = runWith(clock, Effect.sync { runs.incrementAndGet() }.repeatWhile(Schedule.spaced(100.milliseconds)) { it < 3 })
        assertEquals(Success(3), result)
        assertEquals(listOf(100, 100).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `repeatWhile returns the last value when its schedule is exhausted first`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeatWhile(Schedule.recurs(1)) { true })
        assertEquals(Success(2), result)
        assertEquals(2, runs.get())
    }

    @Test
    fun `repeatUntil without a schedule repeats at once and returns the last value`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        assertEquals(Success(4), runWith(clock, Effect.sync { runs.incrementAndGet() }.repeatUntil { it == 4 }))
        assertEquals(4, runs.get())
        assertEquals(List(3) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `repeatUntil with a schedule spaces the runs by the schedule's delay`() {
        val clock = FakeClock()
        val runs = AtomicInteger()
        val result = runWith(clock, Effect.sync { runs.incrementAndGet() }.repeatUntil(Schedule.exponential(10.milliseconds)) { it == 4 })
        assertEquals(Success(4), result)
        assertEquals(listOf(10, 20, 40).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `repeatWhile stops at the first failure`() {
        val runs = AtomicInteger()
        val program: Effect<Int, String> = Effect.defer {
            val run = runs.incrementAndGet()
            if (run == 2) Effect.fail("broke") else Effect.success(run)
        }
        assertEquals(Failure("broke"), runWith(FakeClock(), program.repeatWhile { true }))
    }

    @Test
    fun `repeatOrElse handles a failure during repetition`() {
        val runs = AtomicInteger()
        val program: Effect<Int, String> = Effect.defer {
            val run = runs.incrementAndGet()
            if (run == 3) Effect.fail("broke on $run") else Effect.success(run)
        }
        val recovered: Effect<Int, Nothing> = program.repeatOrElse(Schedule.recurs(5)) { error -> Effect.success(error.length) }
        assertEquals(Success("broke on 3".length), runWith(FakeClock(), recovered))
        assertEquals(3, runs.get())
    }

    @Test
    fun `repeatOrElse returns the schedule's output when nothing fails`() {
        val recovered: Effect<Int, Nothing> = Effect.success("fine").repeatOrElse(Schedule.recurs(2)) { _: Nothing -> Effect.success(-1) }
        assertEquals(Success(2), runWith(FakeClock(), recovered))
    }

    @Test
    fun `spaced waits the full delay after each run ends`() {
        val clock = FakeClock()
        val start = clock.instant()
        val starts = CopyOnWriteArrayList<Instant>()
        val run = Effect.sync { starts.add(clock.instant()); clock.advance(30.milliseconds) }
        runWith(clock, run.repeat(Schedule.spaced(100.milliseconds) and Schedule.recurs(3))).successValue()
        assertEquals(List(3) { 100.milliseconds }, clock.delays)
        assertEquals(listOf(0L, 130L, 260L, 390L), starts.map { java.time.Duration.between(start, it).toMillis() })
    }
}
