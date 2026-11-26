package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class EffectBlockTest {
    private val runtime = EffectRuntime.create()

    private fun <A, E> causeOf(exit: Exit<A, E>): Cause<E> = assertIs<Exit.Failure<E>>(exit).cause

    private sealed interface Problem {
        data class Missing(val key: String) : Problem

        data class Invalid(val reason: String) : Problem
    }

    context(_: Binder<E>)
    private fun <E> requirePositive(value: Int, onInvalid: (Int) -> E): Int =
        Effect.success(value).filterOrFail({ it > 0 }, onInvalid).bind()

    context(_: Binder<Problem>)
    private fun lookup(table: Map<String, Int>, key: String): Int =
        Effect.fromNullable(table[key]) { Problem.Missing(key) }.bind()

    @Test
    fun `binds successes and returns the block value`() {
        val program: Effect<Int, String> = effect {
            val one = Effect.success(1).bind()
            val two = Effect.success(2).bind()
            one + two
        }
        assertEquals(Success(3), runtime.runSync(program))
    }

    @Test
    fun `a failed bind exits the block with that failure and skips later lines`() {
        val log = CopyOnWriteArrayList<String>()
        val stop: Effect<Unit, String> = Effect.fail("stop")
        val program: Effect<Int, String> = effect {
            log.add("before")
            stop.bind()
            log.add("after")
            1
        }
        assertEquals(Failure("stop"), runtime.runSync(program))
        assertEquals(listOf("before"), log.toList())
    }

    @Test
    fun `a failed bind does not run later effects in the block`() {
        val calls = AtomicInteger()
        val stop: Effect<Unit, String> = Effect.fail("stop")
        val program: Effect<Int, String> = effect {
            stop.bind()
            Effect.sync { calls.incrementAndGet() }.bind()
        }
        assertEquals(Failure("stop"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }

    @Test
    fun `try finally inside the block runs when a bind fails`() {
        val log = CopyOnWriteArrayList<String>()
        val program: Effect<Int, String> = effect {
            try {
                Effect.fail("stop").bind()
            } finally {
                log.add("finally")
            }
        }
        assertEquals(Failure("stop"), runtime.runSync(program))
        assertEquals(listOf("finally"), log.toList())
    }

    @Test
    fun `catching Exception around a failing bind does not swallow the failure`() {
        val caught = AtomicReference<Exception>()
        val program: Effect<Int, String> = effect {
            try {
                Effect.fail("stop").bind()
            } catch (e: Exception) {
                caught.set(e)
                0
            }
        }
        assertEquals(Failure("stop"), runtime.runSync(program))
        assertNull(caught.get())
    }

    @Test
    fun `a defect from a bound effect exits the block as that defect`() {
        val boom = IllegalStateException("bug")
        val log = CopyOnWriteArrayList<String>()
        val dying: Effect<Unit, String> = Effect.die(boom)
        val program: Effect<Int, String> = effect {
            dying.bind()
            log.add("after")
            1
        }
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(program)))
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `nested effect blocks compose`() {
        val inner: Effect<Int, String> = effect { Effect.success(20).bind() + 1 }
        val program: Effect<Int, String> = effect {
            val fromInner = inner.bind()
            val fromNested = effect<Int, String> { Effect.success(fromInner).bind() * 2 }.bind()
            fromNested
        }
        assertEquals(Success(42), runtime.runSync(program))
    }

    @Test
    fun `a failure in a nested block exits the outer block`() {
        val log = CopyOnWriteArrayList<String>()
        val program: Effect<Int, String> = effect {
            val value = effect<Int, String> { Effect.fail("inner failed").bind() }.bind()
            log.add("after")
            value
        }
        assertEquals(Failure("inner failed"), runtime.runSync(program))
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `a nested block with its own error type can be recovered before binding`() {
        val program: Effect<Int, String> = effect {
            val recovered = effect<Int, Int> { Effect.fail(7).bind() }.catch { code -> Effect.success(code * 10) }.bind()
            recovered + 1
        }
        assertEquals(Success(71), runtime.runSync(program))
    }

    @Test
    fun `a bind on the outer binder inside a nested block exits the outer block`() {
        val log = CopyOnWriteArrayList<String>()
        val program: Effect<Int, String> = effect {
            val outer = contextOf<Binder<String>>()
            val value = effect<Int, Int> { outer.bind(Effect.fail("outer failed")) }
                .mapError { code -> "inner code ${code + 1}" }
                .bind()
            log.add("after")
            value
        }
        assertEquals(Failure("outer failed"), runtime.runSync(program))
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `a helper declared with a Binder context binds into the caller's block`() {
        val accept: Effect<Int, String> = effect { requirePositive(5) { "not positive $it" } + 1 }
        val reject: Effect<Int, String> = effect { requirePositive(-5) { "not positive $it" } + 1 }
        assertEquals(Success(6), runtime.runSync(accept))
        assertEquals(Failure("not positive -5"), runtime.runSync(reject))
    }

    @Test
    fun `a helper that binds a sealed error subtype works in a block of the sealed type`() {
        val table = mapOf("a" to 1, "b" to 2)
        val found: Effect<Int, Problem> = effect { lookup(table, "a") + lookup(table, "b") }
        val missing: Effect<Int, Problem> = effect { lookup(table, "a") + lookup(table, "z") }
        assertEquals(Success(3), runtime.runSync(found))
        assertEquals(Failure(Problem.Missing("z")), runtime.runSync(missing))
    }

    @Test
    fun `loops and conditionals work inside the block`() {
        val visited = CopyOnWriteArrayList<Int>()
        val program: Effect<Int, String> = effect {
            var total = 0
            for (n in 1..10) {
                val value = Effect.sync { visited.add(n); n }.bind()
                if (value % 2 == 0) total += value
                if (total > 10) Effect.fail("too big at $n").bind()
            }
            total
        }
        assertEquals(Failure("too big at 6"), runtime.runSync(program))
        assertEquals((1..6).toList(), visited.toList())
    }

    @Test
    fun `a while loop with many binds completes`() {
        val program: Effect<Int, Nothing> = effect {
            var count = 0
            while (count < 100_000) count = Effect.success(count + 1).bind()
            count
        }
        assertEquals(Success(100_000), runtime.runSync(program))
    }

    @Test
    fun `a thrown exception in the block is a defect`() {
        val boom = IllegalStateException("thrown in block")
        val program: Effect<Int, String> = effect {
            Effect.success(1).bind()
            throw boom
        }
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(program)))
    }

    @Test
    fun `the block runs on the fiber thread`() {
        val caller = Thread.currentThread()
        val program: Effect<Thread, Nothing> = effect { Effect.sync { Thread.currentThread() }.bind() }
        assertEquals(Success(caller), runtime.runSync(program))
    }

    @Test
    fun `a Binder that escapes its block dies with a clear IllegalStateException when used later`() {
        val escaped = AtomicReference<Binder<String>>()
        runtime.runSync(effect<Unit, String> { escaped.set(contextOf<Binder<String>>()) })
        val exit = runtime.runExit(Effect.sync { escaped.get().bind(Effect.success(1)) })
        val defect = causeOf(exit).defects.single()
        assertIs<IllegalStateException>(defect)
        assertContains(defect.message.orEmpty(), "bind()")
    }

    @Test
    fun `a Binder that escapes its block is rejected even outside any runtime`() {
        val escaped = AtomicReference<Binder<String>>()
        runtime.runSync(effect<Unit, String> { escaped.set(contextOf<Binder<String>>()) })
        val thrown = runCatching { escaped.get().bind(Effect.success(1)) }.exceptionOrNull()
        assertIs<IllegalStateException>(thrown)
    }

    @Test
    fun `the error type is inferred from the expected type`() {
        val narrow: Effect<String, Problem.Missing> = Effect.fail(Problem.Missing("k"))
        val wide: Effect<String, Problem> = effect { narrow.bind() }
        val unfailing: Effect<Int, Nothing> = effect { Effect.success(1).bind() }
        val explicit = effect<Int, String> { Effect.success(2).bind() }
        val typed: Effect<Int, String> = explicit
        assertEquals(Failure(Problem.Missing("k")), runtime.runSync(wide))
        assertEquals(Success(1), runtime.runSync(unfailing))
        assertEquals(Success(2), runtime.runSync(typed))
    }

    @Test
    fun `a block that binds nothing succeeds with its value`() {
        val program: Effect<String, String> = effect { "plain" }
        assertEquals(Success("plain"), runtime.runSync(program))
    }

    @Test
    fun `binding the same effect value twice runs it twice`() {
        val runs = AtomicInteger()
        val step = Effect.sync { runs.incrementAndGet() }
        val program: Effect<List<Int>, Nothing> = effect { listOf(step.bind(), step.bind()) }
        assertEquals(Success(listOf(1, 2)), runtime.runSync(program))
    }

    @Test
    fun `a failure recovered inside the bound effect does not exit the block`() {
        val boom = IllegalStateException("bug")
        val program: Effect<String, String> = effect {
            val recovered = Effect.die(boom).catchDefect { Effect.success("recovered ${it.message}") }.bind()
            "$recovered then continued"
        }
        assertEquals(Success("recovered bug then continued"), runtime.runSync(program))
    }
}
