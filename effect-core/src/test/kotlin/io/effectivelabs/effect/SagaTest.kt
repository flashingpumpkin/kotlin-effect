package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SagaTest {
    private data object Declined

    private val log = CopyOnWriteArrayList<String>()
    private val runtime = EffectRuntime.create()

    private fun step(name: String): Effect<String, Declined> = Effect.sync {
        log += "did $name"
        name
    }

    private fun undo(name: String): Effect<Unit, Nothing> = Effect.sync { log += "undid $name" }.asUnit()

    @Test
    fun `a saga that succeeds undoes nothing`() {
        val saga: Effect<String, Declined> = Effect.saga {
            val reserved = step("reserve").compensate(::undo).bind()
            val charged = step("charge").compensate(::undo).bind()
            "$reserved and $charged"
        }

        assertEquals(Success("reserve and charge"), runtime.runSync(saga))
        assertEquals(listOf("did reserve", "did charge"), log)
    }

    @Test
    fun `a failed step undoes the completed steps in reverse order`() {
        val saga: Effect<String, Declined> = Effect.saga {
            step("reserve").compensate(::undo).bind()
            step("charge").compensate(::undo).bind()
            Effect.fail(Declined).compensate { undo("confirm") }.bind()
            step("notify").compensate(::undo).bind()
        }

        assertEquals(Failure(Declined), runtime.runSync(saga))
        assertEquals(listOf("did reserve", "did charge", "undid charge", "undid reserve"), log)
    }

    @Test
    fun `the undo action receives the value its step produced`() {
        val saga: Effect<Int, Declined> = Effect.saga {
            Effect.success(42).compensate { value -> Effect.sync { log += "undid $value" } }.bind()
            raise(Declined)
        }

        runtime.runSync(saga)

        assertEquals(listOf("undid 42"), log)
    }

    @Test
    fun `a step without an undo action is left alone`() {
        val saga: Effect<String, Declined> = Effect.saga {
            step("reserve").compensate(::undo).bind()
            step("audit").bind()
            raise(Declined)
        }

        runtime.runSync(saga)

        assertEquals(listOf("did reserve", "did audit", "undid reserve"), log)
    }

    @Test
    fun `a defect in a later step undoes the completed steps`() {
        val saga: Effect<String, Declined> = Effect.saga {
            step("reserve").compensate(::undo).bind()
            Effect.die(IllegalStateException("bug")).bind()
        }

        val exit = runtime.runExit(saga)

        assertTrue(assertIs<Exit.Failure<Declined>>(exit).cause.hasDies())
        assertEquals(listOf("did reserve", "undid reserve"), log)
    }

    @Test
    fun `interrupting a saga undoes the completed steps`() {
        val interrupted = effect<Exit<String, Declined>, Nothing> {
            val waiting = Deferred.make<Unit, Nothing>().bind()
            val saga: Effect<String, Declined> = Effect.saga {
                step("reserve").compensate(::undo).bind()
                waiting.succeed(Unit).bind()
                Effect.never.bind()
            }
            val fiber = saga.fork().bind()
            waiting.await().bind()
            fiber.interrupt().bind()
        }

        val exit = (runtime.runSync(interrupted) as Success).value

        assertTrue(assertIs<Exit.Failure<Declined>>(exit).cause.hasInterrupts())
        assertEquals(listOf("did reserve", "undid reserve"), log)
    }

    @Test
    fun `a step can be timed out and the earlier steps are undone`() {
        val hanging: Effect<String, Declined> = Effect.never
        val saga: Effect<String, Declined> = Effect.saga {
            step("reserve").compensate(::undo).bind()
            hanging.timeout(10.seconds) { Declined }.compensate { undo("charge") }.bind()
        }

        assertEquals(Failure(Declined), runWith(FakeClock(), saga))
        assertEquals(listOf("did reserve", "undid reserve"), log)
    }

    @Test
    fun `a defect in one undo action does not stop the others`() {
        val saga: Effect<String, Declined> = Effect.saga {
            step("reserve").compensate(::undo).bind()
            step("charge").compensate { Effect.die(IllegalStateException("refund is down")) }.bind()
            raise(Declined)
        }

        val exit = runtime.runExit(saga)

        val cause = assertIs<Exit.Failure<Declined>>(exit).cause
        assertEquals(listOf("refund is down"), cause.defects.map { it.message })
        assertEquals(listOf("did reserve", "did charge", "undid reserve"), log)
    }

    @Test
    fun `compensate works in any scope`() {
        val scoped: Effect<String, Declined> = Effect.scoped {
            step("reserve").compensate(::undo).bind()
            raise(Declined)
        }

        runtime.runSync(scoped)

        assertEquals(listOf("did reserve", "undid reserve"), log)
    }

    @Test
    fun `a saga nested in a saga is undone when the outer one fails later`() {
        val inner: Effect<String, Declined> = Effect.saga { step("inner").compensate(::undo).bind() }
        val outer: Effect<String, Declined> = Effect.saga {
            inner.compensate { undo("whole inner saga") }.bind()
            raise(Declined)
        }

        runtime.runSync(outer)

        assertEquals(listOf("did inner", "undid whole inner saga"), log)
    }
}
