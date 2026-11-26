package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RunningTest {
    private val runtime = EffectRuntime.create()

    @Test
    fun `runSync returns a success as Success`() {
        assertEquals(Success(1), runtime.runSync(Effect.success(1)))
    }

    @Test
    fun `runSync returns a typed failure as Failure`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("bad"), runtime.runSync(failing))
    }

    @Test
    fun `runSync throws FiberFailure for a defect, carrying the cause and the original throwable`() {
        val boom = IllegalStateException("bug")
        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(Effect.sync { throw boom }) }
        assertEquals(Cause.die(boom), thrown.failure)
        assertSame(boom, thrown.cause)
        assertContains(thrown.message.orEmpty(), "bug")
    }

    @Test
    fun `runSync throws FiberFailure for a cause that mixes a typed failure and a defect`() {
        val boom = IllegalStateException("bug")
        val mixed = Cause.fail("bad").combine(Cause.die(boom))
        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(Effect.failCause(mixed)) }
        assertEquals<Cause<Any?>>(mixed, thrown.failure)
        assertSame(boom, thrown.cause)
    }

    @Test
    fun `runSync throws FiberFailure for an interruption`() {
        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(Effect.interrupt) }
        assertTrue(thrown.failure.hasInterruptsOnly())
    }

    @Test
    fun `runExit never throws and returns the exit`() {
        val boom = IllegalStateException("bug")
        assertEquals(Exit.success(1), runtime.runExit(Effect.success(1)))
        assertEquals(Exit.fail("bad"), runtime.runExit(Effect.fail("bad")))
        assertEquals(Exit.die(boom), runtime.runExit(Effect.sync { throw boom }))
        val interrupted = runtime.runExit(Effect.interrupt)
        assertTrue(assertIs<Exit.Failure<Nothing>>(interrupted).cause.hasInterruptsOnly())
    }

    @Test
    fun `runFuture completes with a success`() {
        assertEquals(Success(3), runtime.runFuture(Effect.success(3)).get(5, TimeUnit.SECONDS))
    }

    @Test
    fun `runFuture completes normally with a typed failure`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("bad"), runtime.runFuture(failing).get(5, TimeUnit.SECONDS))
    }

    @Test
    fun `runFuture completes exceptionally with a FiberFailure for a defect`() {
        val boom = IllegalStateException("bug")
        val future = runtime.runFuture(Effect.sync { throw boom })
        val thrown = assertFailsWith<ExecutionException> { future.get(5, TimeUnit.SECONDS) }
        val failure = assertIs<FiberFailure>(thrown.cause)
        assertEquals(Cause.die(boom), failure.failure)
        assertSame(boom, failure.cause)
    }

    @Test
    fun `runFork then join through runSync returns the fiber's value`() {
        val fiber = runtime.runFork(Effect.success(5).map { it * 2 })
        assertEquals(Success(10), runtime.runSync(fiber.join()))
    }

    @Test
    fun `runFork then join through runSync returns the fiber's typed failure`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        val fiber = runtime.runFork(failing)
        assertEquals(Failure("bad"), runtime.runSync(fiber.join()))
    }

    @Test
    fun `runFork then join rethrows the fiber's defect`() {
        val boom = IllegalStateException("bug")
        val fiber = runtime.runFork(Effect.sync { throw boom })
        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(fiber.join()) }
        assertEquals(Cause.die(boom), thrown.failure)
    }

    @Test
    fun `runFork runs the effect on another thread`() {
        val caller = Thread.currentThread()
        val fiber = runtime.runFork(Effect.sync { Thread.currentThread() })
        val seen = runtime.runSync(fiber.join())
        assertNotSame(caller, assertIs<Success<Thread>>(seen).value)
    }

    @Test
    fun `the root fiber runs on the calling thread`() {
        val caller = Thread.currentThread()
        val seen = AtomicReference<Thread>()
        val program = Effect.sync { seen.set(Thread.currentThread()) }
            .andThen(Effect.success(1).map { Thread.currentThread() })
        assertEquals(Success(caller), runtime.runSync(program))
        assertSame(caller, seen.get())
        assertSame(caller, assertIs<Exit.Success<Thread>>(runtime.runExit(Effect.sync { Thread.currentThread() })).value)
    }

    @Test
    fun `a nested runSync called inside Effect sync works`() {
        val program = Effect.sync { runtime.runSync(Effect.success(20).map { it + 1 }) }
            .flatMap { inner -> Effect.fromResult(inner).map { it * 2 } }
        assertEquals(Success(42), runtime.runSync(program))
    }

    @Test
    fun `a nested runSync failure does not fail the outer effect`() {
        val inner: Effect<Int, String> = Effect.fail("inner")
        val program = Effect.sync { runtime.runSync(inner) }
        assertEquals(Success(Failure("inner")), runtime.runSync(program))
    }

    @Test
    fun `a nested runSync inside an effect block works`() {
        val program: Effect<Int, String> = effect {
            val before = Effect.success(1).bind()
            val nested = Effect.sync { runtime.runSync(Effect.success(2)) }.bind()
            val after = Effect.success(3).bind()
            before + assertIs<Success<Int>>(nested).value + after
        }
        assertEquals(Success(6), runtime.runSync(program))
    }

    @Test
    fun `the same runtime runs effects one after another`() {
        repeat(3) { round -> assertEquals(Success(round), runtime.runSync(Effect.success(round))) }
    }
}
