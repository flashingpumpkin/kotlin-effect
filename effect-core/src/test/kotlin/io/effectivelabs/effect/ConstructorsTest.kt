package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

class ConstructorsTest {
    private val runtime = EffectRuntime.create()

    private fun <A, E> causeOf(exit: Exit<A, E>): Cause<E> = assertIs<Exit.Failure<E>>(exit).cause

    private class FixedClock(private val instant: Instant, private val nanos: Long) : Clock {
        override fun instant(): Instant = instant

        override fun nanoTime(): Long = nanos

        override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.unit
    }

    @Test
    fun `succeed returns its value`() {
        assertEquals(Exit.Success(42), runtime.runExit(Effect.success(42)))
    }

    @Test
    fun `fail produces a typed failure`() {
        assertEquals(Exit.Failure(Cause.fail("boom")), runtime.runExit(Effect.fail("boom")))
        assertEquals(Failure("boom"), runtime.runSync(Effect.fail("boom")))
    }

    @Test
    fun `failCause fails with the whole cause unchanged`() {
        val boom = IllegalStateException("bug")
        val cause = Cause.fail("typed").combine(Cause.die(boom)).combine(Cause.interrupt(FiberId("#other")))
        assertEquals(Exit.Failure(cause), runtime.runExit(Effect.failCause(cause)))
    }

    @Test
    fun `die produces a defect`() {
        val boom = IllegalStateException("bug")
        val exit = runtime.runExit(Effect.die(boom))
        assertEquals(Cause.die(boom), causeOf(exit))
        assertTrue(causeOf(exit).failures.isEmpty())
    }

    @Test
    fun `sync runs its block when the effect runs and returns its value`() {
        val runs = AtomicInteger()
        val program = Effect.sync { runs.incrementAndGet() }
        assertEquals(0, runs.get())
        assertEquals(Success(1), runtime.runSync(program))
    }

    @Test
    fun `a throw inside sync is a defect, not a typed failure`() {
        val boom = IllegalArgumentException("bad")
        val exit = runtime.runExit(Effect.sync { throw boom })
        assertEquals(Cause.die(boom), causeOf(exit))
    }

    @Test
    fun `attempt turns a thrown exception into a typed error`() {
        val boom = IllegalArgumentException("bad")
        val program: Effect<Int, Throwable> = Effect.attempt { throw boom }
        val result = runtime.runSync(program)
        assertSame(boom, assertIs<Failure<Throwable>>(result).reason)
    }

    @Test
    fun `attempt succeeds with the block value`() {
        assertEquals(Success(3), runtime.runSync(Effect.attempt { 1 + 2 }))
    }

    @Test
    fun `attempt with a mapper maps the thrown exception into the error type`() {
        val program: Effect<Int, String> = Effect.attempt({ thrown -> "mapped ${thrown.message}" }) { throw IllegalStateException("bad") }
        assertEquals(Failure("mapped bad"), runtime.runSync(program))
    }

    @Test
    fun `attempt does not catch an Error, which becomes a defect`() {
        val error = AssertionError("not an exception")
        val plain: Effect<Int, Throwable> = Effect.attempt { throw error }
        val mapped: Effect<Int, String> = Effect.attempt({ "caught" }) { throw error }
        assertEquals(Cause.die(error), causeOf(runtime.runExit(plain)))
        assertEquals(Cause.die(error), causeOf(runtime.runExit(mapped)))
    }

    @Test
    fun `a throw inside the attempt mapper is a defect`() {
        val mapperBug = IllegalStateException("mapper bug")
        val program: Effect<Int, String> = Effect.attempt({ throw mapperBug }) { throw IllegalArgumentException("bad") }
        assertEquals(Cause.die(mapperBug), causeOf(runtime.runExit(program)))
    }

    @Test
    fun `an InterruptedException inside attempt is interruption, not a typed error`() {
        val program: Effect<Int, Throwable> = Effect.attempt { throw InterruptedException("stop") }
        val exit = runtime.runExit(program)
        Thread.interrupted()
        assertTrue(causeOf(exit).hasInterruptsOnly(), "cause was ${causeOf(exit)}")
    }

    @Test
    fun `defer runs nothing at construction and builds the effect on each run`() {
        val built = AtomicInteger()
        val program = Effect.defer { Effect.success(built.incrementAndGet()) }
        assertEquals(0, built.get())
        assertEquals(Success(1), runtime.runSync(program))
        assertEquals(Success(2), runtime.runSync(program))
    }

    @Test
    fun `a throw while deferring is a defect`() {
        val boom = IllegalStateException("bad build")
        val program: Effect<Int, String> = Effect.defer { throw boom }
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(program)))
    }

    @Test
    fun `promise succeeds with an already completed future`() {
        assertEquals(Success("done"), runtime.runSync(Effect.future { CompletableFuture.completedFuture("done") }))
    }

    @Test
    fun `promise with a failed future is a defect carrying the original exception`() {
        val boom = IllegalStateException("rejected")
        val exit = runtime.runExit(Effect.future { CompletableFuture.failedFuture<String>(boom) })
        assertEquals(Cause.die(boom), causeOf(exit))
    }

    @Test
    fun `promise unwraps the completion exception of a dependent stage`() {
        val boom = IllegalStateException("rejected later")
        val exit = runtime.runExit(Effect.future { CompletableFuture.completedFuture(1).thenApply<Int> { throw boom } })
        assertEquals(Cause.die(boom), causeOf(exit))
    }

    @Test
    fun `promise waits for a future completed later from another thread`() {
        val program = Effect.future {
            val future = CompletableFuture<Int>()
            Thread.ofPlatform().start {
                Thread.sleep(20)
                future.complete(7)
            }
            future
        }
        assertEquals(Success(7), runtime.runSync(program))
    }

    @Test
    fun `promise does not call its block until the effect runs`() {
        val calls = AtomicInteger()
        val program = Effect.future { CompletableFuture.completedFuture(calls.incrementAndGet()) }
        assertEquals(0, calls.get())
        assertEquals(Success(1), runtime.runSync(program))
        assertEquals(Success(2), runtime.runSync(program))
    }

    @Test
    fun `attemptFuture turns a failed future into a typed error`() {
        val boom = IllegalStateException("rejected")
        val result = runtime.runSync(Effect.attemptFuture { CompletableFuture.failedFuture<Int>(boom) })
        assertSame(boom, assertIs<Failure<Throwable>>(result).reason)
    }

    @Test
    fun `attemptFuture succeeds with a completed future`() {
        assertEquals(Success(5), runtime.runSync(Effect.attemptFuture { CompletableFuture.completedFuture(5) }))
    }

    @Test
    fun `attemptFuture with a mapper maps the failure`() {
        val program: Effect<Int, String> = Effect.attemptFuture({ "mapped ${it.message}" }) {
            CompletableFuture.failedFuture(IllegalStateException("rejected"))
        }
        assertEquals(Failure("mapped rejected"), runtime.runSync(program))
    }

    @Test
    fun `attemptFuture sees a failure completed later from another thread as a typed error`() {
        val boom = IllegalStateException("late")
        val program = Effect.attemptFuture {
            val future = CompletableFuture<Int>()
            Thread.ofPlatform().start {
                Thread.sleep(20)
                future.completeExceptionally(boom)
            }
            future
        }
        assertEquals(Failure(boom), runtime.runSync(program))
    }

    @Test
    fun `attemptFuture turns a throw from the block that builds the future into a typed error`() {
        val boom = IllegalStateException("could not start")
        val program: Effect<Int, Throwable> = Effect.attemptFuture { throw boom }
        assertEquals(Failure(boom), runtime.runSync(program))
    }

    @Test
    fun `callback resumes with the effect passed to resume`() {
        val program = Effect.callback<Int, String> { resume ->
            resume(Effect.success(9))
            Effect.unit
        }
        assertEquals(Success(9), runtime.runSync(program))
    }

    @Test
    fun `callback can resume with a typed failure`() {
        val program = Effect.callback<Int, String> { resume ->
            resume(Effect.fail("nope"))
            Effect.unit
        }
        assertEquals(Failure("nope"), runtime.runSync(program))
    }

    @Test
    fun `callback takes the first resume and ignores later ones`() {
        val program = Effect.callback<Int, String> { resume ->
            resume(Effect.success(1))
            resume(Effect.success(2))
            resume(Effect.fail("late"))
            Effect.unit
        }
        assertEquals(Success(1), runtime.runSync(program))
    }

    @Test
    fun `callback waits for a resume from another thread and ignores a second one`() {
        val secondDelivered = java.util.concurrent.CountDownLatch(1)
        val program = Effect.callback<String, Nothing> { resume ->
            Thread.ofPlatform().start {
                Thread.sleep(20)
                resume(Effect.success("first"))
                resume(Effect.success("second"))
                secondDelivered.countDown()
            }
            Effect.unit
        }
        assertEquals(Success("first"), runtime.runSync(program))
        secondDelivered.await()
    }

    @Test
    fun `callback does not register until the effect runs`() {
        val registered = AtomicInteger()
        val program = Effect.callback<Int, Nothing> { resume ->
            resume(Effect.success(registered.incrementAndGet()))
            Effect.unit
        }
        assertEquals(0, registered.get())
        assertEquals(Success(1), runtime.runSync(program))
        assertEquals(Success(2), runtime.runSync(program))
    }

    @Test
    fun `fromResult lifts a success and a failure`() {
        assertEquals(Success(1), runtime.runSync(Effect.fromResult(Success(1))))
        assertEquals(Failure("bad"), runtime.runSync(Effect.fromResult(Failure("bad"))))
    }

    @Test
    fun `fromNullable succeeds with a present value and fails with the built error for null`() {
        val present: String? = "here"
        val absent: String? = null
        assertEquals(Success("here"), runtime.runSync(Effect.fromNullable(present) { "missing" }))
        assertEquals(Failure("missing"), runtime.runSync(Effect.fromNullable(absent) { "missing" }))
    }

    @Test
    fun `fromNullable builds its error only when the effect runs`() {
        val built = AtomicInteger()
        val absent: String? = null
        val program = Effect.fromNullable(absent) { built.incrementAndGet() }
        assertEquals(0, built.get())
        assertEquals(Failure(1), runtime.runSync(program))
    }

    @Test
    fun `done replays every kind of exit`() {
        val boom = IllegalStateException("bug")
        val exits: List<Exit<Int, String>> = listOf(
            Exit.success(1),
            Exit.fail("bad"),
            Exit.die(boom),
            Exit.interrupt(FiberId("#other")),
            Exit.failCause(Cause.fail("bad").combine(Cause.die(boom))),
        )
        exits.forEach { exit -> assertEquals(exit, runtime.runExit(Effect.done(exit))) }
    }

    @Test
    fun `unit succeeds with Unit`() {
        assertEquals(Success(Unit), runtime.runSync(Effect.unit))
    }

    @Test
    fun `now and currentTimeMillis read the runtime clock`() {
        val instant = Instant.parse("2024-01-02T03:04:05.678Z")
        val clocked = EffectRuntime.create(clock = FixedClock(instant, 123L))
        assertEquals(Success(instant), clocked.runSync(Effect.now()))
        assertEquals(Success(instant.toEpochMilli()), clocked.runSync(Effect.currentTimeMillis()))
    }

    @Test
    fun `nanoTime reads the runtime clock`() {
        val clocked = EffectRuntime.create(clock = FixedClock(Instant.EPOCH, 987_654_321L))
        assertEquals(Success(987_654_321L), clocked.runSync(Effect.nanoTime()))
    }

    @Test
    fun `the clock is read when the effect runs, not when it is built`() {
        val reads = AtomicInteger()
        val counting = object : Clock {
            override fun instant(): Instant = Instant.ofEpochSecond(reads.incrementAndGet().toLong())

            override fun nanoTime(): Long = 0

            override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.unit
        }
        val clocked = EffectRuntime.create(clock = counting)
        val program = Effect.currentTimeMillis()
        assertEquals(0, reads.get())
        assertEquals(Success(1_000L), clocked.runSync(program))
        assertEquals(Success(2_000L), clocked.runSync(program))
    }

    @Test
    fun `random with a seeded runtime is deterministic`() {
        val first = EffectRuntime.create(random = Random.seeded(42))
        val second = EffectRuntime.create(random = Random.seeded(42))
        val draw = Effect.random { listOf(it.nextInt(), it.nextInt(), it.nextBetween(0, 10)) }
        val expected = java.util.Random(42).let { listOf(it.nextInt(), it.nextInt(), it.nextInt(0, 10)) }
        assertEquals(Success(expected), first.runSync(draw))
        assertEquals(Success(expected), second.runSync(draw))
    }

    @Test
    fun `random draws advance the seeded sequence across runs`() {
        val seeded = EffectRuntime.create(random = Random.seeded(7))
        val draw = Effect.random { it.nextLong() }
        val reference = java.util.Random(7)
        assertEquals(Success(reference.nextLong()), seeded.runSync(draw))
        assertEquals(Success(reference.nextLong()), seeded.runSync(draw))
    }

    @Test
    fun `random gives every primitive draw from the runtime source`() {
        val seeded = EffectRuntime.create(random = Random.seeded(3))
        val reference = java.util.Random(3)
        val drawn = seeded.runSync(Effect.random { listOf<Any>(it.nextInt(), it.nextLong(), it.nextDouble(), it.nextBoolean()) })
        assertEquals(Success(listOf<Any>(reference.nextInt(), reference.nextLong(), reference.nextDouble(), reference.nextBoolean())), drawn)
    }

    @Test
    fun `random does not draw until the effect runs`() {
        val draws = AtomicReference<Int>(0)
        val program = Effect.random { draws.updateAndGet { it + 1 } }
        assertEquals(0, draws.get())
        assertEquals(Success(1), runtime.runSync(program))
    }
}
