package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RateLimiterAndCircuitBreakerTest {
    private sealed interface PaymentError {
        data object Unavailable : PaymentError
        data object CardDeclined : PaymentError
        data class CircuitOpen(val until: Instant) : PaymentError
    }

    private val clock = FakeClock()
    private val runtime = EffectRuntime.create(clock = clock)
    private val calls = AtomicInteger()
    private val start = clock.instant()

    private fun counted(outcome: Effect<String, PaymentError> = Effect.success("ok")): Effect<String, PaymentError> =
        Effect.defer {
            calls.incrementAndGet()
            outcome
        }

    private fun protect(breaker: CircuitBreaker, effect: Effect<String, PaymentError>) =
        runtime.runSync(breaker.protect("payments", effect, refused = { PaymentError.CircuitOpen(it) }) { it is PaymentError.Unavailable })

    @Test
    fun `a burst up to the limit runs at once and the next run waits for a token`() {
        val limiter = RateLimiter(limit = 5, per = 1.seconds)

        repeat(5) { runtime.runSync(limiter.limit("quotes", counted())) }
        val before = clock.delays.size
        runtime.runSync(limiter.limit("quotes", counted()))

        assertEquals(0, before)
        assertEquals(listOf(200.milliseconds), clock.delays)
        assertEquals(6, calls.get())
    }

    @Test
    fun `tokens come back with time, up to the burst`() {
        val limiter = RateLimiter(limit = 5, per = 1.seconds)
        repeat(5) { runtime.runSync(limiter.limit("quotes", counted())) }

        clock.advance(10.seconds)
        repeat(5) { runtime.runSync(limiter.limit("quotes", counted())) }
        val refused = runtime.runSync(limiter.limitOrElse("quotes", counted()) { wait -> Effect.success("wait $wait") })

        assertEquals(Success("wait 200ms"), refused)
        assertEquals(emptyList(), clock.delays)
    }

    @Test
    fun `each key has a limit of its own`() {
        val limiter = RateLimiter(limit = 1, per = 1.seconds)

        val first = runtime.runSync(limiter.limitOrElse("tenant-a", counted()) { Effect.success("limited") })
        val second = runtime.runSync(limiter.limitOrElse("tenant-a", counted()) { Effect.success("limited") })
        val other = runtime.runSync(limiter.limitOrElse("tenant-b", counted()) { Effect.success("limited") })

        assertEquals(listOf(Success("ok"), Success("limited"), Success("ok")), listOf<Any>(first, second, other))
    }

    @Test
    fun `a limited effect that is refused does not run`() {
        val limiter = RateLimiter(limit = 1, per = 1.seconds)
        runtime.runSync(limiter.limit("k", counted()))

        runtime.runSync(limiter.limitOrElse("k", counted()) { Effect.success("limited") })

        assertEquals(1, calls.get())
    }

    @Test
    fun `fifty fibers under one limit never run faster than the limit allows`() {
        val limiter = RateLimiter(limit = 10, per = 1.seconds, burst = 1)
        val real = EffectRuntime.create(clock = clock)

        real.runSync(Effect.forEach((1..50).toList(), Concurrency.Unbounded) { limiter.limit("k", counted()) })

        assertEquals(50, calls.get())
        val elapsed: Duration = java.time.Duration.between(start, clock.instant()).toMillis().milliseconds
        assertTrue(elapsed >= 4_900.milliseconds, "fifty runs at ten a second took only $elapsed")
    }

    @Test
    fun `a take that carries an older instant does not give time back to the bucket`() {
        val store = InMemoryRateLimitStore()
        fun take(afterMillis: Long) = (runtime.runSync(store.take("k", start.plusMillis(afterMillis), 1, 100.milliseconds)) as Success).value

        val first = take(0)
        val refilled = take(100)
        val stale = take(50)
        val tooSoon = take(150)

        assertEquals(listOf(Duration.ZERO, Duration.ZERO), listOf(first, refilled))
        assertTrue(stale > Duration.ZERO, "a stale take was granted")
        assertEquals(50.milliseconds, tooSoon)
    }

    @Test
    fun `the circuit opens after the threshold of failures in a row and refuses without calling`() {
        val breaker = CircuitBreaker(failureThreshold = 3, openFor = 30.seconds)

        repeat(3) { assertEquals(Failure(PaymentError.Unavailable), protect(breaker, counted(Effect.fail(PaymentError.Unavailable)))) }
        val refused = protect(breaker, counted())

        assertEquals(Failure(PaymentError.CircuitOpen(start.plusSeconds(30))), refused)
        assertEquals(3, calls.get())
    }

    @Test
    fun `a success in between clears the count`() {
        val breaker = CircuitBreaker(failureThreshold = 3, openFor = 30.seconds)

        repeat(2) { protect(breaker, counted(Effect.fail(PaymentError.Unavailable))) }
        protect(breaker, counted())
        repeat(2) { protect(breaker, counted(Effect.fail(PaymentError.Unavailable))) }

        assertEquals(Success("ok"), protect(breaker, counted()))
    }

    @Test
    fun `an error that does not count leaves the circuit closed, and a defect counts`() {
        val breaker = CircuitBreaker(failureThreshold = 2, openFor = 30.seconds)

        repeat(5) { protect(breaker, counted(Effect.fail(PaymentError.CardDeclined))) }
        val stillClosed = protect(breaker, counted())
        repeat(2) { runtime.runExit(breaker.protect("payments", Effect.die(IllegalStateException("bug")), refused = { PaymentError.CircuitOpen(it) })) }
        val open = protect(breaker, counted())

        assertEquals(Success("ok"), stillClosed)
        assertEquals(Failure(PaymentError.CircuitOpen(start.plusSeconds(30))), open)
    }

    @Test
    fun `after the open time one trial goes through and its success closes the circuit`() {
        val breaker = CircuitBreaker(failureThreshold = 1, openFor = 30.seconds)
        protect(breaker, counted(Effect.fail(PaymentError.Unavailable)))

        clock.advance(30.seconds)
        val trial = protect(breaker, counted())
        val after = protect(breaker, counted())

        assertEquals(listOf(Success("ok"), Success("ok")), listOf<Any>(trial, after))
    }

    @Test
    fun `a failed trial opens the circuit again for the full time`() {
        val breaker = CircuitBreaker(failureThreshold = 3, openFor = 30.seconds)
        repeat(3) { protect(breaker, counted(Effect.fail(PaymentError.Unavailable))) }

        clock.advance(30.seconds)
        protect(breaker, counted(Effect.fail(PaymentError.Unavailable)))
        val refused = protect(breaker, counted())

        assertEquals(Failure(PaymentError.CircuitOpen(start.plusSeconds(60))), refused)
        assertEquals(4, calls.get())
    }

    @Test
    fun `while a trial is under way other calls are refused`() {
        val breaker = CircuitBreaker(failureThreshold = 1, openFor = 30.seconds)
        protect(breaker, counted(Effect.fail(PaymentError.Unavailable)))
        clock.advance(30.seconds)
        val during = effect<Any, Nothing> {
            val started = Deferred.make<Unit, Nothing>().bind()
            val gate = Deferred.make<Unit, Nothing>().bind()
            val slowTrial = started.succeed(Unit).andThen(gate.await()).andThen(counted())
            val trial = breaker.protect("payments", slowTrial, refused = { PaymentError.CircuitOpen(it) }).fork().bind()
            started.await().bind()
            val other = breaker.protect("payments", counted(), refused = { PaymentError.CircuitOpen(it) }).result().bind()
            gate.succeed(Unit).bind()
            trial.join().result().bind() to other
        }

        val (trial, other) = (runtime.runSync(during) as Success).value as Pair<*, *>

        assertEquals(Success("ok"), trial)
        assertTrue(other is Failure<*> && other.reason is PaymentError.CircuitOpen)
    }

    @Test
    fun `each key has a circuit of its own`() {
        val breaker = CircuitBreaker(failureThreshold = 1, openFor = 30.seconds)
        protect(breaker, counted(Effect.fail(PaymentError.Unavailable)))

        val other = runtime.runSync(breaker.protect("ledger", counted(), refused = { PaymentError.CircuitOpen(it) }))

        assertEquals(Success("ok"), other)
    }
}
