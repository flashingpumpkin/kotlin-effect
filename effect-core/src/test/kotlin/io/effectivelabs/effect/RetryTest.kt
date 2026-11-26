package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class RetryTest {
    @Test
    fun `retries typed failures until the effect succeeds`() {
        val attempts = AtomicInteger()
        val flaky: Effect<String, String> = Effect.defer {
            if (attempts.incrementAndGet() < 3) Effect.fail("not yet") else Effect.success("done")
        }
        assertEquals(Success("done"), runWith(FakeClock(), flaky.retry(Schedule.recurs(5))))
        assertEquals(3, attempts.get())
    }

    @Test
    fun `does not retry a defect`() {
        val attempts = AtomicInteger()
        val dying: Effect<Int, String> = Effect.defer { attempts.incrementAndGet(); Effect.die(IllegalStateException("bug")) }
        val clock = FakeClock()
        val exit = exitWith(clock, dying.retry(Schedule.forever))
        assertEquals("bug", assertIs<Exit.Failure<String>>(exit).cause.defects.single().message)
        assertEquals(1, attempts.get())
        assertEquals(emptyList(), clock.delays)
    }

    @Test
    fun `does not retry a defect thrown inside sync`() {
        val attempts = AtomicInteger()
        val throwing: Effect<Int, String> = Effect.sync { attempts.incrementAndGet(); error("thrown") }
        val exit = exitWith(FakeClock(), throwing.retry(Schedule.forever))
        assertEquals("thrown", assertIs<Exit.Failure<String>>(exit).cause.defects.single().message)
        assertEquals(1, attempts.get())
    }

    @Test
    fun `does not retry an interruption`() {
        val attempts = AtomicInteger()
        val interrupted: Effect<Int, String> = Effect.defer { attempts.incrementAndGet(); Effect.interrupt }
        val exit = exitWith(FakeClock(), interrupted.retry(Schedule.forever))
        assertTrue(assertIs<Exit.Failure<String>>(exit).cause.hasInterruptsOnly())
        assertEquals(1, attempts.get())
    }

    @Test
    fun `stops retrying when the retrying fiber is interrupted`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val failing: Effect<Int, String> = Effect.sync { started.countDown() }.andThen(Effect.yieldNow).andThen(Effect.fail("again"))
        val exit = exitWith(
            FakeClock(),
            Effect.defer {
                failing.retry(Schedule.forever).fork().flatMap { fiber ->
                    Effect.sync { started.await() }.andThen(fiber.interrupt())
                }
            },
        )
        val inner = assertIs<Exit.Success<Exit<Int, String>>>(exit).value
        assertTrue(assertIs<Exit.Failure<String>>(inner).cause.hasInterruptsOnly())
    }

    @Test
    fun `returns the last error when the schedule is exhausted`() {
        val attempts = AtomicInteger()
        val failing: Effect<Int, String> = Effect.defer { Effect.fail("e${attempts.incrementAndGet()}") }
        assertEquals(Failure("e4"), runWith(FakeClock(), failing.retry(Schedule.recurs(3))))
        assertEquals(4, attempts.get())
    }

    @Test
    fun `sleeps the schedule's delays between attempts`() {
        val clock = FakeClock()
        val failing: Effect<Int, String> = Effect.fail("no")
        runWith(clock, failing.retry(Schedule.exponential(100.milliseconds) and Schedule.recurs(3)))
        assertEquals(listOf(100, 200, 400).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `stops retrying after the first success`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val flaky: Effect<Int, String> = Effect.defer {
            val attempt = attempts.incrementAndGet()
            if (attempt <= 2) Effect.fail("fail $attempt") else Effect.success(attempt)
        }
        assertEquals(Success(3), runWith(clock, flaky.retry(Schedule.spaced(10.milliseconds))))
        assertEquals(3, attempts.get())
        assertEquals(listOf(10, 10).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `retryWhile without a schedule retries at once and returns the first error that does not match`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val failing: Effect<Int, Int> = Effect.defer { Effect.fail(attempts.incrementAndGet()) }
        assertEquals(Failure(3), runWith(clock, failing.retryWhile { it < 3 }))
        assertEquals(3, attempts.get())
        assertEquals(List(2) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `retryWhile with a schedule spaces the attempts by the schedule`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val failing: Effect<Int, Int> = Effect.defer { Effect.fail(attempts.incrementAndGet()) }
        assertEquals(Failure(3), runWith(clock, failing.retryWhile(Schedule.spaced(50.milliseconds)) { it < 3 }))
        assertEquals(listOf(50, 50).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `retryWhile returns the last error when its schedule is exhausted first`() {
        val attempts = AtomicInteger()
        val failing: Effect<Int, Int> = Effect.defer { Effect.fail(attempts.incrementAndGet()) }
        assertEquals(Failure(2), runWith(FakeClock(), failing.retryWhile(Schedule.recurs(1)) { true }))
        assertEquals(2, attempts.get())
    }

    @Test
    fun `retryUntil without a schedule retries at once and returns the first error that matches`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val failing: Effect<Int, Int> = Effect.defer { Effect.fail(attempts.incrementAndGet()) }
        assertEquals(Failure(4), runWith(clock, failing.retryUntil { it == 4 }))
        assertEquals(4, attempts.get())
        assertEquals(List(3) { Duration.ZERO }, clock.delays)
    }

    @Test
    fun `retryUntil with a schedule spaces the attempts by the schedule`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val failing: Effect<Int, Int> = Effect.defer { Effect.fail(attempts.incrementAndGet()) }
        assertEquals(Failure(3), runWith(clock, failing.retryUntil(Schedule.exponential(10.milliseconds)) { it == 3 }))
        assertEquals(listOf(10, 20).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `retryUntil succeeds when the effect succeeds before the predicate matches`() {
        val attempts = AtomicInteger()
        val flaky: Effect<String, String> = Effect.defer {
            if (attempts.incrementAndGet() < 3) Effect.fail("transient") else Effect.success("ok")
        }
        assertEquals(Success("ok"), runWith(FakeClock(), flaky.retryUntil { it == "fatal" }))
    }

    @Test
    fun `retryOrElse receives the last error and the schedule's output`() {
        val attempts = AtomicInteger()
        val failing: Effect<String, String> = Effect.defer { Effect.fail("e${attempts.incrementAndGet()}") }
        val recovered = failing.retryOrElse(Schedule.recurs(2)) { error, out -> Effect.success("fallback after $error with $out") }
        assertEquals(Success("fallback after e3 with 2"), runWith(FakeClock(), recovered))
    }

    @Test
    fun `retryOrElse is not called when a retry succeeds`() {
        val attempts = AtomicInteger()
        val flaky: Effect<String, String> = Effect.defer {
            if (attempts.incrementAndGet() < 2) Effect.fail("once") else Effect.success("ok")
        }
        val recovered = flaky.retryOrElse(Schedule.recurs(2)) { _, _ -> Effect.success("fallback") }
        assertEquals(Success("ok"), runWith(FakeClock(), recovered))
    }

    @Test
    fun `retryOrElse can fail with a new error type`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        val recovered: Effect<Int, Int> = failing.retryOrElse(Schedule.recurs(1)) { error, _ -> Effect.fail(error.length) }
        assertEquals(Failure(3), runWith(FakeClock(), recovered))
    }

    @Test
    fun `feeds each error to the schedule as its input`() {
        val seen = CopyOnWriteArrayList<String>()
        val attempts = AtomicInteger()
        val failing: Effect<Int, String> = Effect.defer { Effect.fail("e${attempts.incrementAndGet()}") }
        val schedule = Schedule.identity<String>().mapInput { error: String -> seen.add(error); error } and Schedule.recurs(2)
        val recovered = failing.retryOrElse(schedule) { _, out -> Effect.success(out.first.length) }
        assertEquals(Success(2), runWith(FakeClock(), recovered))
        assertEquals(listOf("e1", "e2", "e3"), seen.toList())
    }

    @Test
    fun `a retried effect runs again from the start on each attempt`() {
        val log = CopyOnWriteArrayList<String>()
        val attempts = AtomicInteger()
        val program: Effect<Int, String> = Effect.sync { log.add("start") }.flatMap {
            Effect.defer { if (attempts.incrementAndGet() < 3) Effect.fail("again") else Effect.success(attempts.get()) }
        }
        assertEquals(Success(3), runWith(FakeClock(), program.retry(Schedule.forever)))
        assertEquals(listOf("start", "start", "start"), log.toList())
    }
}
