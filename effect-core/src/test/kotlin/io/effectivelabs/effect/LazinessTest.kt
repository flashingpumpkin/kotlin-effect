package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class LazinessTest {
    private val runtime = EffectRuntime.create()

    @Test
    fun `building an effect from every constructor and operator runs nothing`() {
        val log = CopyOnWriteArrayList<String>()
        val built: List<Effect<Any?, Any?>> = listOf(
            Effect.sync { log.add("sync") },
            Effect.attempt { log.add("attempt") },
            Effect.defer { log.add("defer"); Effect.unit },
            Effect.future { log.add("promise"); CompletableFuture.completedFuture(1) },
            Effect.attemptFuture { log.add("attemptFuture"); CompletableFuture.completedFuture(1) },
            Effect.callback<Int, Nothing> { resume -> log.add("callback"); resume(Effect.success(1)); Effect.unit },
            effect<Int, Nothing> { log.add("effect"); 1 },
            Effect.success(1).map { log.add("map") },
            Effect.success(1).flatMap { log.add("flatMap"); Effect.unit },
            Effect.success(1).tap { log.add("tap"); Effect.unit },
            Effect.fail("e").catch { log.add("catch"); Effect.unit },
            Effect.fail("e").mapError { log.add("mapError") },
            Effect.forEach(listOf(1, 2)) { log.add("forEach"); Effect.unit },
            Effect.iterate(0, { it < 1 }) { log.add("iterate"); Effect.success(it + 1) },
            Effect.loop(0, { it < 1 }, { it + 1 }) { log.add("loop"); Effect.unit },
            Effect.reduce(listOf(1), 0) { acc, n -> log.add("reduce"); Effect.success(acc + n) },
            Effect.sync { log.add("forever") }.forever(),
            Effect.sync { log.add("replicate") }.replicate(2),
            Effect.random { log.add("random") },
            Effect.now().map { log.add("now") },
        )
        assertEquals(20, built.size)
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `an effect value run twice runs its side effect twice`() {
        val runs = AtomicInteger()
        val program = Effect.sync { runs.incrementAndGet() }
        assertEquals(Success(1), runtime.runSync(program))
        assertEquals(Success(2), runtime.runSync(program))
    }

    @Test
    fun `an effect block run twice runs its body twice`() {
        val runs = AtomicInteger()
        val program: Effect<Int, Nothing> = effect { Effect.sync { runs.incrementAndGet() }.bind() * 10 }
        assertEquals(Success(10), runtime.runSync(program))
        assertEquals(Success(20), runtime.runSync(program))
    }

    @Test
    fun `a composed program run twice repeats every step in order`() {
        val log = CopyOnWriteArrayList<String>()
        val program = Effect.sync { log.add("a") }
            .andThen(Effect.sync { log.add("b") })
            .flatMap { Effect.sync { log.add("c") } }
        runtime.runSync(program)
        runtime.runSync(program)
        assertEquals(listOf("a", "b", "c", "a", "b", "c"), log.toList())
    }

    @Test
    fun `collecting operators keep no state between runs`() {
        val forEach = Effect.forEach(1..3) { Effect.success(it * 2) }
        val loop = Effect.loop(0, { it < 3 }, { it + 1 }) { Effect.success(it) }
        val reduce = Effect.reduce(1..4, 0) { acc, n -> Effect.success(acc + n) }
        val findFirst = Effect.findFirst(1..5) { Effect.success(it > 2) }
        val iterate = Effect.iterate(1, { it < 100 }) { Effect.success(it * 2) }
        repeat(2) {
            assertEquals(Success(listOf(2, 4, 6)), runtime.runSync(forEach))
            assertEquals(Success(listOf(0, 1, 2)), runtime.runSync(loop))
            assertEquals(Success(10), runtime.runSync(reduce))
            assertEquals(Success(Success(3)), runtime.runSync(findFirst))
            assertEquals(Success(128), runtime.runSync(iterate))
        }
    }

    @Test
    fun `a Ref made by an effect value is a fresh Ref on every run`() {
        val program = Ref.make(0).flatMap { ref -> ref.updateAndGet { it + 1 } }
        assertEquals(Success(1), runtime.runSync(program))
        assertEquals(Success(1), runtime.runSync(program))
    }

    @Test
    fun `a failing effect value fails the same way on every run`() {
        val attempts = AtomicInteger()
        val program = Effect.sync { attempts.incrementAndGet() }.flatMap { Effect.fail("failed after $it") }
        val first = runtime.runExit(program)
        val second = runtime.runExit(program)
        assertEquals(Exit.fail("failed after 1"), first)
        assertEquals(Exit.fail("failed after 2"), second)
        assertEquals(2, attempts.get())
    }
}
