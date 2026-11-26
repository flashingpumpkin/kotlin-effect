package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private sealed interface FetchError {
    data object Timeout : FetchError

    data class Unavailable(val status: Int) : FetchError

    data class Rejected(val reason: String) : FetchError
}

private val FetchError.isTransient: Boolean get() = this is FetchError.Timeout || this is FetchError.Unavailable

class ScheduleProductUsageTest {
    private fun backoff(): Schedule<Any?, Pair<Duration, Int>> = Schedule.exponential(200.milliseconds).jittered() and Schedule.recurs(3)

    @Test
    fun `jittered exponential backoff with three recurrences retries at most three times near 200, 400 and 800 ms`() {
        val clock = FakeClock()
        val attempts = AtomicInteger()
        val failing: Effect<String, FetchError> = Effect.defer { attempts.incrementAndGet(); Effect.fail(FetchError.Timeout) }
        assertEquals(Failure(FetchError.Timeout), runWith(clock, failing.retry(backoff())))
        assertEquals(4, attempts.get())
        val expected = listOf(200, 400, 800).map { it.milliseconds }
        assertEquals(expected.size, clock.delays.size)
        clock.delays.zip(expected).forEach { (delay, base) ->
            assertTrue(delay >= base * 0.8 && delay <= base * 1.2, "$delay is outside 0.8 to 1.2 of $base")
        }
    }

    @Test
    fun `retryWhile with a backoff retries transient errors and returns the first permanent one`() {
        val clock = FakeClock()
        val errors = listOf(FetchError.Timeout, FetchError.Unavailable(503), FetchError.Rejected("bad request"), FetchError.Timeout)
        val attempts = AtomicInteger()
        val fetch: Effect<String, FetchError> = Effect.defer { Effect.fail(errors[attempts.getAndIncrement()]) }
        val result = runWith(clock, fetch.retryWhile(backoff()) { it.isTransient })
        assertEquals(Failure(FetchError.Rejected("bad request")), result)
        assertEquals(3, attempts.get())
        assertEquals(2, clock.delays.size)
    }

    @Test
    fun `retryWhile with a backoff returns the last transient error when the backoff is exhausted`() {
        val attempts = AtomicInteger()
        val fetch: Effect<String, FetchError> = Effect.defer { Effect.fail(FetchError.Unavailable(500 + attempts.incrementAndGet())) }
        assertEquals(Failure(FetchError.Unavailable(504)), runWith(FakeClock(), fetch.retryWhile(backoff()) { it is FetchError.Unavailable }))
    }

    @Test
    fun `retryWhile with a backoff returns the value once a transient error clears`() {
        val attempts = AtomicInteger()
        val fetch: Effect<String, FetchError> = Effect.defer {
            if (attempts.incrementAndGet() < 3) Effect.fail(FetchError.Timeout) else Effect.success("payload")
        }
        assertEquals(Success("payload"), runWith(FakeClock(), fetch.retryWhile(backoff()) { it.isTransient }))
    }

    @Test
    fun `a capped backoff never waits longer than the cap`() {
        val clock = FakeClock()
        val capped = Schedule.exponential(100.milliseconds).modifyDelay { _, delay -> minOf(delay, 300.milliseconds) } and Schedule.recurs(5)
        val failing: Effect<Int, String> = Effect.fail("down")
        runWith(clock, failing.retry(capped))
        assertEquals(listOf(100, 200, 300, 300, 300).map { it.milliseconds }, clock.delays)
    }

    @Test
    fun `a backoff that falls back to a slow poll uses andThen`() {
        val clock = FakeClock()
        val schedule = (Schedule.exponential(10.milliseconds) and Schedule.recurs(2)).map { it.first } andThen
            (Schedule.spaced(1000.milliseconds) and Schedule.recurs(1)).map { 1000.milliseconds }
        val failing: Effect<Int, String> = Effect.fail("down")
        runWith(clock, failing.retry(schedule))
        assertEquals(listOf(10, 20, 1000).map { it.milliseconds }, clock.delays)
    }
}
