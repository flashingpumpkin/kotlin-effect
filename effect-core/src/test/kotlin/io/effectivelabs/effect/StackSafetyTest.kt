package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class StackSafetyTest {
    private val runtime = EffectRuntime.create()

    @Test
    fun `one million left-nested flatMaps run without overflowing the stack`() {
        val program = (1..1_000_000).fold<Int, Effect<Int, Nothing>>(Effect.success(0)) { acc, _ -> acc.flatMap { Effect.success(it + 1) } }
        assertEquals(Success(1_000_000), runtime.runSync(program))
    }

    @Test
    fun `one million right-nested flatMaps built recursively with defer run without overflowing the stack`() {
        fun sumTo(n: Int): Effect<Long, Nothing> =
            if (n == 0) Effect.success(0L) else Effect.success(n).flatMap { value -> Effect.defer { sumTo(n - 1) }.map { it + value } }
        assertEquals(Success(500_000_500_000L), runtime.runSync(sumTo(1_000_000)))
    }

    @Test
    fun `a recursive loop of one million steps through defer runs in constant stack`() {
        fun countDown(n: Int): Effect<Int, Nothing> = if (n == 0) Effect.success(0) else Effect.defer { countDown(n - 1) }
        assertEquals(Success(0), runtime.runSync(countDown(1_000_000)))
    }

    @Test
    fun `one million left-nested maps and catches run without overflowing the stack`() {
        val mapped = (1..1_000_000).fold<Int, Effect<Int, Nothing>>(Effect.success(0)) { acc, _ -> acc.map { it + 1 } }
        assertEquals(Success(1_000_000), runtime.runSync(mapped))
        val failing: Effect<Int, String> = Effect.fail("bad")
        val caught = (1..1_000_000).fold(failing) { acc, _ -> acc.catch { Effect.fail(it) } }
        assertEquals(Failure("bad"), runtime.runSync(caught))
    }

    @Test
    fun `a failure unwinds one million pending flatMaps`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        val calls = AtomicInteger()
        val program = (1..1_000_000).fold(failing) { acc, _ -> acc.flatMap { Effect.success(calls.incrementAndGet()) } }
        assertEquals(Failure("bad"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }

    @Test
    fun `forEach over 500,000 items completes in order`() {
        val result = runtime.runSync(Effect.forEach(1..500_000, Concurrency.Sequential) { Effect.success(it) })
        val values = assertIs<Success<List<Int>>>(result).value
        assertEquals(500_000, values.size)
        assertEquals((1..500_000).toList(), values)
    }

    @Test
    fun `iterate over one million steps completes`() {
        assertEquals(Success(1_000_000), runtime.runSync(Effect.iterate(0, { it < 1_000_000 }) { Effect.success(it + 1) }))
    }

    @Test
    fun `reduce over one million items completes`() {
        assertEquals(Success(500_000_500_000L), runtime.runSync(Effect.reduce(1..1_000_000, 0L) { acc, n -> Effect.success(acc + n) }))
    }

    @Test
    fun `loop over 500,000 steps completes`() {
        val result = runtime.runSync(Effect.loop(0, { it < 500_000 }, { it + 1 }) { Effect.success(it) })
        assertEquals(500_000, assertIs<Success<List<Int>>>(result).value.size)
    }

    @Test
    fun `forever runs until a failure after 200,000 iterations`() {
        val count = AtomicInteger()
        val step: Effect<Unit, String> = Effect.sync { count.incrementAndGet() }
            .flatMap { n -> if (n == 200_000) Effect.fail("stopped at $n") else Effect.unit }
        assertEquals(Failure("stopped at 200000"), runtime.runSync(step.forever()))
        assertEquals(200_000, count.get())
    }

    @Test
    fun `eventually survives 100,000 failed attempts`() {
        val attempts = AtomicInteger()
        val flaky = Effect.sync { attempts.incrementAndGet() }.flatMap { n -> if (n < 100_000) Effect.fail("attempt $n") else Effect.success(n) }
        assertEquals(Success(100_000), runtime.runSync(flaky.eventually()))
    }
}
