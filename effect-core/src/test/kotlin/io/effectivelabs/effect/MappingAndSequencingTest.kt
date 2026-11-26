package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MappingAndSequencingTest {
    private val runtime = EffectRuntime.create()

    private fun <A, E> causeOf(exit: Exit<A, E>): Cause<E> = assertIs<Exit.Failure<E>>(exit).cause

    private fun samples(): List<Effect<Int, String>> {
        val boom = IllegalStateException("bug")
        return listOf(
            Effect.success(0),
            Effect.success(7),
            Effect.success(-3),
            Effect.fail("bad"),
            Effect.die(boom),
            Effect.failCause(Cause.fail("bad").combine(Cause.die(boom))),
        )
    }

    @Test
    fun `map transforms the success value`() {
        assertEquals(Success("3"), runtime.runSync(Effect.success(3).map { it.toString() }))
    }

    @Test
    fun `map leaves a failure untouched and does not call the function`() {
        val calls = AtomicInteger()
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("bad"), runtime.runSync(failing.map { calls.incrementAndGet() }))
        assertEquals(0, calls.get())
    }

    @Test
    fun `a throw inside map is a defect`() {
        val boom = IllegalStateException("bug")
        val exit = runtime.runExit(Effect.success(1).map { throw boom })
        assertEquals(Cause.die(boom), causeOf(exit))
    }

    @Test
    fun `mapError transforms the typed error and leaves success alone`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure(3), runtime.runSync(failing.mapError { it.length }))
        assertEquals(Success(1), runtime.runSync(Effect.success(1).mapError { _: Nothing -> 0 }))
    }

    @Test
    fun `mapError leaves a defect untouched`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        val calls = AtomicInteger()
        val exit = runtime.runExit(dying.mapError { calls.incrementAndGet() })
        assertEquals(Cause.die(boom), causeOf(exit))
        assertEquals(0, calls.get())
    }

    @Test
    fun `mapError maps every typed error in a cause and keeps the other reasons`() {
        val boom = IllegalStateException("bug")
        val cause = Cause.fail("a").combine(Cause.die(boom)).combine(Cause.fail("bcd"))
        val exit = runtime.runExit(Effect.failCause(cause).mapError { it.length })
        assertEquals(Cause.fail(1).combine(Cause.die(boom)).combine(Cause.fail(3)), causeOf(exit))
    }

    @Test
    fun `mapBoth maps whichever channel the effect ends on`() {
        val ok: Effect<Int, String> = Effect.success(2)
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Success(4), runtime.runSync(ok.mapBoth({ it.length }, { it * 2 })))
        assertEquals(Failure(3), runtime.runSync(bad.mapBoth({ it.length }, { it * 2 })))
    }

    @Test
    fun `asUnit discards the value and keeps a failure`() {
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Success(Unit), runtime.runSync(Effect.success(5).asUnit()))
        assertEquals(Failure("bad"), runtime.runSync(bad.asUnit()))
    }

    @Test
    fun `flip swaps success and typed failure`() {
        val ok: Effect<Int, String> = Effect.success(1)
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure(1), runtime.runSync(ok.flip()))
        assertEquals(Success("bad"), runtime.runSync(bad.flip()))
    }

    @Test
    fun `flip twice is the identity for a success, a typed failure and a defect`() {
        val boom = IllegalStateException("bug")
        val cases: List<Effect<Int, String>> = listOf(Effect.success(7), Effect.fail("bad"), Effect.die(boom))
        cases.forEach { sample -> assertEquals(runtime.runExit(sample), runtime.runExit(sample.flip().flip())) }
    }

    @Test
    fun `flip keeps a defect as a defect`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.flip())))
    }

    @Test
    fun `merge moves the error into the success channel`() {
        val bad: Effect<String, String> = Effect.fail("bad")
        val ok: Effect<String, String> = Effect.success("ok")
        assertEquals(Success("bad"), runtime.runSync(bad.merge()))
        assertEquals(Success("ok"), runtime.runSync(ok.merge()))
    }

    @Test
    fun `flatMap sequences and passes the value along`() {
        val log = CopyOnWriteArrayList<String>()
        val program = Effect.sync { log.add("first"); 2 }.flatMap { n -> Effect.sync { log.add("second $n"); n * 3 } }
        assertEquals(Success(6), runtime.runSync(program))
        assertEquals(listOf("first", "second 2"), log.toList())
    }

    @Test
    fun `flatMap does not run the continuation after a failure`() {
        val calls = AtomicInteger()
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("bad"), runtime.runSync(bad.flatMap { Effect.sync { calls.incrementAndGet() } }))
        assertEquals(0, calls.get())
    }

    @Test
    fun `flatMap widens the error type to a common supertype`() {
        val first: Effect<Int, IllegalArgumentException> = Effect.success(1)
        val program: Effect<Int, RuntimeException> = first.flatMap { Effect.fail(IllegalStateException("second")) }
        val result = runtime.runSync(program)
        assertEquals("second", assertIs<Failure<RuntimeException>>(result).reason.message)
    }

    @Test
    fun `a throw inside a flatMap function is a defect`() {
        val boom = IllegalStateException("bug")
        val program: Effect<Int, String> = Effect.success(1).flatMap { throw boom }
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(program)))
    }

    @Test
    fun `andThen runs the next effect and keeps its value`() {
        val log = CopyOnWriteArrayList<String>()
        val program = Effect.sync { log.add("a"); 1 }.andThen(Effect.sync { log.add("b"); 2 })
        assertEquals(Success(2), runtime.runSync(program))
        assertEquals(listOf("a", "b"), log.toList())
    }

    @Test
    fun `andThen skips the next effect after a failure`() {
        val calls = AtomicInteger()
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("bad"), runtime.runSync(bad.andThen(Effect.sync { calls.incrementAndGet() })))
        assertEquals(0, calls.get())
    }

    @Test
    fun `flatten runs the inner effect`() {
        val nested: Effect<Effect<Int, String>, String> = Effect.success(Effect.success(4))
        val nestedFailure: Effect<Effect<Int, String>, String> = Effect.success(Effect.fail("inner"))
        assertEquals(Success(4), runtime.runSync(nested.flatten()))
        assertEquals(Failure("inner"), runtime.runSync(nestedFailure.flatten()))
    }

    @Test
    fun `tap runs a side effect and keeps the original value`() {
        val seen = AtomicInteger()
        assertEquals(Success(8), runtime.runSync(Effect.success(8).tap { n -> Effect.sync { seen.set(n) } }))
        assertEquals(8, seen.get())
    }

    @Test
    fun `a failing tap fails the whole effect`() {
        val program: Effect<Int, String> = Effect.success(8).tap { Effect.fail("tap failed") }
        assertEquals(Failure("tap failed"), runtime.runSync(program))
    }

    @Test
    fun `zip pairs both values in order`() {
        val log = CopyOnWriteArrayList<String>()
        val left = Effect.sync { log.add("left"); 1 }
        val right = Effect.sync { log.add("right"); "two" }
        assertEquals(Success(1 to "two"), runtime.runSync(left.zip(right, Concurrency.Sequential)))
        assertEquals(listOf("left", "right"), log.toList())
    }

    @Test
    fun `zip stops at the first failure and does not run the right side`() {
        val calls = AtomicInteger()
        val left: Effect<Int, String> = Effect.fail("left failed")
        assertEquals(Failure("left failed"), runtime.runSync(left.zip(Effect.sync { calls.incrementAndGet() })))
        assertEquals(0, calls.get())
    }

    @Test
    fun `zipWith combines both values`() {
        assertEquals(Success(7), runtime.runSync(Effect.success(3).zipWith(Effect.success(4), Concurrency.Sequential) { a, b -> a + b }))
    }

    @Test
    fun `zipWith fails with the right failure when the left succeeds`() {
        val right: Effect<Int, String> = Effect.fail("right failed")
        assertEquals(Failure("right failed"), runtime.runSync(Effect.success(3).zipWith(right) { a, b -> a + b }))
    }

    @Test
    fun `filterOrFail keeps a passing value and fails a rejected one`() {
        assertEquals(Success(4), runtime.runSync(Effect.success(4).filterOrFail({ it % 2 == 0 }) { "odd $it" }))
        assertEquals(Failure("odd 3"), runtime.runSync(Effect.success(3).filterOrFail({ it % 2 == 0 }) { "odd $it" }))
    }

    @Test
    fun `filterOrElse replaces a rejected value with the fallback effect`() {
        val program = { n: Int -> Effect.success(n).filterOrElse({ it > 0 }) { rejected -> Effect.success(-rejected) } }
        assertEquals(Success(5), runtime.runSync(program(5)))
        assertEquals(Success(5), runtime.runSync(program(-5)))
    }

    @Test
    fun `filterOrDie turns a rejected value into a defect`() {
        val boom = IllegalStateException("negative")
        val passing: Effect<Int, String> = Effect.success(1).filterOrDie({ it > 0 }) { boom }
        val rejected: Effect<Int, String> = Effect.success(-1).filterOrDie({ it > 0 }) { boom }
        assertEquals(Success(1), runtime.runSync(passing))
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(rejected)))
    }

    @Test
    fun `functor identity law holds`() {
        samples().forEach { sample -> assertEquals(runtime.runExit(sample), runtime.runExit(sample.map { it })) }
    }

    @Test
    fun `functor composition law holds`() {
        val f = { n: Int -> n + 1 }
        val g = { n: Int -> n * 10 }
        samples().forEach { sample ->
            assertEquals(runtime.runExit(sample.map(f).map(g)), runtime.runExit(sample.map { g(f(it)) }))
        }
    }

    @Test
    fun `monad left identity law holds`() {
        val f = { n: Int -> if (n > 0) Effect.success(n * 2) else Effect.fail("not positive $n") }
        listOf(-1, 0, 1, 42).forEach { value ->
            assertEquals(runtime.runExit(f(value)), runtime.runExit(Effect.success(value).flatMap(f)))
        }
    }

    @Test
    fun `monad right identity law holds`() {
        samples().forEach { sample ->
            assertEquals(runtime.runExit(sample), runtime.runExit(sample.flatMap { Effect.success(it) }))
        }
    }

    @Test
    fun `monad associativity law holds`() {
        val f = { n: Int -> if (n == 0) Effect.fail("zero") else Effect.success(n + 1) }
        val g = { n: Int -> if (n > 5) Effect.fail("too big $n") else Effect.success(n * 2) }
        samples().forEach { sample ->
            assertEquals(
                runtime.runExit(sample.flatMap(f).flatMap(g)),
                runtime.runExit(sample.flatMap { f(it).flatMap(g) }),
            )
        }
    }
}
