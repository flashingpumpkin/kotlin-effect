package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SequentialCollectingTest {
    private val runtime = EffectRuntime.create()

    private fun <A, E> causeOf(exit: Exit<A, E>): Cause<E> = assertIs<Exit.Failure<E>>(exit).cause

    @Test
    fun `forEach collects results in input order and runs effects in order`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.forEach(listOf(3, 1, 2), Concurrency.Sequential) { n -> Effect.sync { log.add(n); n * 10 } }
        assertEquals(Success(listOf(30, 10, 20)), runtime.runSync(program))
        assertEquals(listOf(3, 1, 2), log.toList())
    }

    @Test
    fun `forEach stops at the first failure and does not run later effects`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.forEach(1..5, Concurrency.Sequential) { n ->
            Effect.sync { log.add(n) }.flatMap { if (n == 3) Effect.fail("failed at $n") else Effect.success(n) }
        }
        assertEquals(Failure("failed at 3"), runtime.runSync(program))
        assertEquals(listOf(1, 2, 3), log.toList())
    }

    @Test
    fun `forEach stops at a defect`() {
        val boom = IllegalStateException("bug")
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.forEach(1..5, Concurrency.Sequential) { n -> Effect.sync { log.add(n); if (n == 2) throw boom; n } }
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(program)))
        assertEquals(listOf(1, 2), log.toList())
    }

    @Test
    fun `forEach over no items succeeds with an empty list`() {
        assertEquals(Success(emptyList()), runtime.runSync(Effect.forEach(emptyList<Int>(), Concurrency.Sequential) { Effect.success(it) }))
    }

    @Test
    fun `forEachDiscard runs every effect in order and returns Unit`() {
        val log = CopyOnWriteArrayList<Int>()
        assertEquals(Success(Unit), runtime.runSync(Effect.forEachDiscard(1..3, Concurrency.Sequential) { n -> Effect.sync { log.add(n) } }))
        assertEquals(listOf(1, 2, 3), log.toList())
    }

    @Test
    fun `forEachDiscard stops at the first failure`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.forEachDiscard(1..5, Concurrency.Sequential) { n ->
            Effect.sync { log.add(n) }.flatMap { if (n == 2) Effect.fail("failed at $n") else Effect.unit }
        }
        assertEquals(Failure("failed at 2"), runtime.runSync(program))
        assertEquals(listOf(1, 2), log.toList())
    }

    @Test
    fun `all over a list collects values in order`() {
        val effects = listOf(Effect.success("a"), Effect.success("b"), Effect.success("c"))
        assertEquals(Success(listOf("a", "b", "c")), runtime.runSync(Effect.all(effects, Concurrency.Sequential)))
    }

    @Test
    fun `all over a list stops at the first failure`() {
        val log = CopyOnWriteArrayList<String>()
        val effects: List<Effect<String, String>> = listOf(
            Effect.sync { log.add("a"); "a" },
            Effect.sync { log.add("b") }.flatMap { Effect.fail("b failed") },
            Effect.sync { log.add("c"); "c" },
        )
        assertEquals(Failure("b failed"), runtime.runSync(Effect.all(effects, Concurrency.Sequential)))
        assertEquals(listOf("a", "b"), log.toList())
    }

    @Test
    fun `all of two effects gives a pair`() {
        assertEquals(Success(1 to "two"), runtime.runSync(Effect.all(Effect.success(1), Effect.success("two"), Concurrency.Sequential)))
    }

    @Test
    fun `all of three effects gives a triple`() {
        val program = Effect.all(Effect.success(1), Effect.success("two"), Effect.success(3.0), Concurrency.Sequential)
        assertEquals(Success(Triple(1, "two", 3.0)), runtime.runSync(program))
    }

    @Test
    fun `all of three effects stops at the first failure`() {
        val calls = AtomicInteger()
        val second: Effect<String, String> = Effect.fail("second failed")
        val program = Effect.all(Effect.success(1), second, Effect.sync { calls.incrementAndGet() }, Concurrency.Sequential)
        assertEquals(Failure("second failed"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }

    @Test
    fun `allSuccesses keeps the successes in order and drops the failures`() {
        val effects: List<Effect<Int, String>> = listOf(Effect.success(1), Effect.fail("x"), Effect.success(3), Effect.fail("y"))
        assertEquals(Success(listOf(1, 3)), runtime.runSync(Effect.allSuccesses(effects, Concurrency.Sequential)))
    }

    @Test
    fun `allSuccesses lets a defect through`() {
        val boom = IllegalStateException("bug")
        val effects: List<Effect<Int, String>> = listOf(Effect.success(1), Effect.die(boom))
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(Effect.allSuccesses(effects, Concurrency.Sequential))))
    }

    @Test
    fun `partition runs every effect and splits successes from failures in order`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.partition(1..6, Concurrency.Sequential) { n ->
            Effect.sync { log.add(n) }.flatMap { if (n % 3 == 0) Effect.fail("bad $n") else Effect.success(n) }
        }
        assertEquals(Success(Partitioned(listOf(1, 2, 4, 5), listOf("bad 3", "bad 6"))), runtime.runSync(program))
        assertEquals((1..6).toList(), log.toList())
    }

    @Test
    fun `validate over a list returns every value when all succeed`() {
        val program = Effect.validate(1..3, Concurrency.Sequential) { n -> Effect.success(n * 2) }
        assertEquals(Success(listOf(2, 4, 6)), runtime.runSync(program))
    }

    @Test
    fun `validate over a list runs every effect and accumulates every error in order`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.validate(1..5, Concurrency.Sequential) { n ->
            Effect.sync { log.add(n) }.flatMap { if (n % 2 == 0) Effect.fail("even $n") else Effect.success(n) }
        }
        assertEquals(Failure(NonEmptyList.of("even 2", "even 4")), runtime.runSync(program))
        assertEquals((1..5).toList(), log.toList())
    }

    @Test
    fun `validate of two effects combines their values`() {
        val program = Effect.validate(Effect.success(2), Effect.success("x"), Concurrency.Sequential) { n, s -> s.repeat(n) }
        assertEquals(Success("xx"), runtime.runSync(program))
    }

    @Test
    fun `validate of two effects accumulates both errors in order`() {
        val first: Effect<Int, String> = Effect.fail("first")
        val second: Effect<String, String> = Effect.fail("second")
        val program = Effect.validate(first, second, Concurrency.Sequential) { n, s -> s.repeat(n) }
        assertEquals(Failure(NonEmptyList.of("first", "second")), runtime.runSync(program))
    }

    @Test
    fun `validate of two effects reports only the error that happened`() {
        val second: Effect<String, String> = Effect.fail("second")
        val program = Effect.validate(Effect.success(1), second, Concurrency.Sequential) { n, s -> s.repeat(n) }
        assertEquals(Failure(NonEmptyList.of("second")), runtime.runSync(program))
    }

    @Test
    fun `validate of three effects combines values and accumulates errors`() {
        val ok = Effect.validate(Effect.success(1), Effect.success(2), Effect.success(3), Concurrency.Sequential) { a, b, c -> a + b + c }
        assertEquals(Success(6), runtime.runSync(ok))
        val first: Effect<Int, String> = Effect.fail("first")
        val third: Effect<Int, String> = Effect.fail("third")
        val bad = Effect.validate(first, Effect.success(2), third, Concurrency.Sequential) { a, b, c -> a + b + c }
        assertEquals(Failure(NonEmptyList.of("first", "third")), runtime.runSync(bad))
    }

    @Test
    fun `reduce folds left to right`() {
        val log = CopyOnWriteArrayList<String>()
        val program = Effect.reduce(listOf("a", "b", "c"), "") { acc, item -> Effect.sync { log.add(item); acc + item } }
        assertEquals(Success("abc"), runtime.runSync(program))
        assertEquals(listOf("a", "b", "c"), log.toList())
    }

    @Test
    fun `reduce stops at the first failure`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.reduce(1..5, 0) { acc, n -> Effect.sync { log.add(n) }.flatMap { if (n == 3) Effect.fail("failed at $acc") else Effect.success(acc + n) } }
        assertEquals(Failure("failed at 3"), runtime.runSync(program))
        assertEquals(listOf(1, 2, 3), log.toList())
    }

    @Test
    fun `reduce over no items returns the initial value`() {
        assertEquals(Success(7), runtime.runSync(Effect.reduce(emptyList<Int>(), 7) { acc, n -> Effect.success(acc + n) }))
    }

    @Test
    fun `filter keeps matching items in order`() {
        val program = Effect.filter(1..10, Concurrency.Sequential) { n -> Effect.success(n % 3 == 0) }
        assertEquals(Success(listOf(3, 6, 9)), runtime.runSync(program))
    }

    @Test
    fun `filter stops at the first failing predicate`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.filter(1..5, Concurrency.Sequential) { n ->
            Effect.sync { log.add(n) }.flatMap { if (n == 2) Effect.fail("bad $n") else Effect.success(true) }
        }
        assertEquals(Failure("bad 2"), runtime.runSync(program))
        assertEquals(listOf(1, 2), log.toList())
    }

    @Test
    fun `exists stops at the first match`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.exists(1..10) { n -> Effect.sync { log.add(n); n > 2 } }
        assertEquals(Success(true), runtime.runSync(program))
        assertEquals(listOf(1, 2, 3), log.toList())
    }

    @Test
    fun `exists is false when nothing matches and false for no items`() {
        assertEquals(Success(false), runtime.runSync(Effect.exists(1..5) { Effect.success(it > 10) }))
        assertEquals(Success(false), runtime.runSync(Effect.exists(emptyList<Int>()) { Effect.success(true) }))
    }

    @Test
    fun `exists fails with the predicate's failure`() {
        val program = Effect.exists(1..5) { n -> if (n == 2) Effect.fail("bad $n") else Effect.success(false) }
        assertEquals(Failure("bad 2"), runtime.runSync(program))
    }

    @Test
    fun `every stops at the first item that does not match`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.every(1..10) { n -> Effect.sync { log.add(n); n < 3 } }
        assertEquals(Success(false), runtime.runSync(program))
        assertEquals(listOf(1, 2, 3), log.toList())
    }

    @Test
    fun `every is true when everything matches and true for no items`() {
        assertEquals(Success(true), runtime.runSync(Effect.every(1..5) { Effect.success(it > 0) }))
        assertEquals(Success(true), runtime.runSync(Effect.every(emptyList<Int>()) { Effect.success(false) }))
    }

    @Test
    fun `findFirst returns the first match and stops`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.findFirst(listOf(5, 8, 10, 12)) { n -> Effect.sync { log.add(n); n % 2 == 0 } }
        assertEquals(Success(Success(8)), runtime.runSync(program))
        assertEquals(listOf(5, 8), log.toList())
    }

    @Test
    fun `findFirst reports that nothing matched`() {
        assertEquals(Success(Failure(NoneMatched)), runtime.runSync(Effect.findFirst(1..3) { Effect.success(it > 3) }))
    }

    @Test
    fun `findFirst stops at a failing predicate`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.findFirst(1..5) { n -> Effect.sync { log.add(n) }.flatMap { if (n == 2) Effect.fail("bad") else Effect.success(false) } }
        assertEquals(Failure("bad"), runtime.runSync(program))
        assertEquals(listOf(1, 2), log.toList())
    }

    @Test
    fun `iterate runs the body while the condition holds and returns the final state`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.iterate(1, { it < 50 }) { n -> Effect.sync { log.add(n); n * 3 } }
        assertEquals(Success(81), runtime.runSync(program))
        assertEquals(listOf(1, 3, 9, 27), log.toList())
    }

    @Test
    fun `iterate returns the initial state when the condition fails at once`() {
        val calls = AtomicInteger()
        assertEquals(Success(100), runtime.runSync(Effect.iterate(100, { it < 50 }) { Effect.success(calls.incrementAndGet()) }))
        assertEquals(0, calls.get())
    }

    @Test
    fun `iterate stops at a failing body`() {
        val program = Effect.iterate(0, { it < 10 }) { n -> if (n == 3) Effect.fail("stuck at $n") else Effect.success(n + 1) }
        assertEquals(Failure("stuck at 3"), runtime.runSync(program))
    }

    @Test
    fun `loop collects the body results for each state in order`() {
        val program = Effect.loop(0, { it < 5 }, { it + 2 }) { s -> Effect.success("s$s") }
        assertEquals(Success(listOf("s0", "s2", "s4")), runtime.runSync(program))
    }

    @Test
    fun `loop stops at the first failing body`() {
        val log = CopyOnWriteArrayList<Int>()
        val program = Effect.loop(0, { it < 10 }, { it + 1 }) { s ->
            Effect.sync { log.add(s) }.flatMap { if (s == 2) Effect.fail("failed at $s") else Effect.success(s) }
        }
        assertEquals(Failure("failed at 2"), runtime.runSync(program))
        assertEquals(listOf(0, 1, 2), log.toList())
    }

    @Test
    fun `replicate runs the effect the given number of times and collects the results`() {
        val count = AtomicInteger()
        assertEquals(Success(listOf(1, 2, 3, 4)), runtime.runSync(Effect.sync { count.incrementAndGet() }.replicate(4)))
    }

    @Test
    fun `replicate zero times runs nothing`() {
        val count = AtomicInteger()
        assertEquals(Success(emptyList()), runtime.runSync(Effect.sync { count.incrementAndGet() }.replicate(0)))
        assertEquals(0, count.get())
    }

    @Test
    fun `replicate stops at the first failure`() {
        val count = AtomicInteger()
        val program: Effect<Int, String> = Effect.sync { count.incrementAndGet() }.flatMap { n -> if (n == 2) Effect.fail("failed at $n") else Effect.success(n) }
        assertEquals(Failure("failed at 2"), runtime.runSync(program.replicate(5)))
        assertEquals(2, count.get())
    }
}
