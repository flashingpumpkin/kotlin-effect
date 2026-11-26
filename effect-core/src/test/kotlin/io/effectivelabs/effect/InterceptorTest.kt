package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class InterceptorTest {
    private data object Declined

    private val log = CopyOnWriteArrayList<String>()

    private fun recording(label: String): Interceptor = Interceptor.around { operation ->
        log += "$label enter ${operation.name}"
        { exit -> log += "$label leave ${operation.name} ${describe(exit)}" }
    }

    private fun describe(exit: Exit<Any?, Any?>): String = when (exit) {
        is Exit.Success -> "success ${exit.value}"
        is Exit.Failure -> when {
            exit.cause.hasInterrupts() -> "interrupted"
            exit.cause.hasDies() -> "died ${exit.cause.defects.first().message}"
            else -> "failed ${exit.cause.failures.first()}"
        }
    }

    private fun runtime(vararg interceptors: Interceptor, clock: Clock = Clock.system()) =
        EffectRuntime.create(clock = clock, interceptors = interceptors.toList())

    @Test
    fun `a named effect runs unchanged when the runtime has no interceptors`() {
        assertEquals(Success(42), runtime().runSync(Effect.success(42).named("answer")))
        assertEquals(Failure(Declined), runtime().runSync(Effect.fail(Declined).named("refusal")))
    }

    @Test
    fun `an interceptor sees the name, the attributes and a success`() {
        val seen = CopyOnWriteArrayList<Operation>()
        val capturing = Interceptor.around { operation ->
            seen += operation
            { }
        }

        val result = runtime(capturing).runSync(Effect.success(42).named("payments.charge", "order" to "o-1", "attempt" to 2))

        assertEquals(Success(42), result)
        assertEquals(listOf("payments.charge" to mapOf<String, Any>("order" to "o-1", "attempt" to 2)), seen.map { it.name to it.attributes })
    }

    @Test
    fun `an interceptor is told how the effect ended`() {
        val runtime = runtime(recording("log"))

        runtime.runSync(Effect.success(1).named("ok"))
        runtime.runSync(Effect.fail(Declined).named("refused"))
        runtime.runExit(Effect.die(IllegalStateException("bug")).named("broken"))

        assertEquals(
            listOf(
                "log enter ok", "log leave ok success 1",
                "log enter refused", "log leave refused failed Declined",
                "log enter broken", "log leave broken died bug",
            ),
            log,
        )
    }

    @Test
    fun `an interceptor is told about an interruption`() {
        val runtime = runtime(recording("log"))
        val interrupted = effect<Unit, Nothing> {
            val started = Deferred.make<Unit, Nothing>().bind()
            val fiber = started.succeed(Unit).andThen(Effect.never).named("waiting").fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }

        runtime.runSync(interrupted)

        assertEquals(listOf("log enter waiting", "log leave waiting interrupted"), log)
    }

    @Test
    fun `the first interceptor is the outermost`() {
        runtime(recording("outer"), recording("inner")).runSync(Effect.success(1).named("op"))

        assertEquals(listOf("outer enter op", "inner enter op", "inner leave op success 1", "outer leave op success 1"), log)
    }

    @Test
    fun `an effect that is not named is not intercepted`() {
        runtime(recording("log")).runSync(Effect.success(1).map { it + 1 })

        assertEquals(emptyList(), log)
    }

    @Test
    fun `nested named effects are each intercepted`() {
        val inner = Effect.success(1).named("inner")
        val outer = inner.map { it + 1 }.named("outer")

        runtime(recording("log")).runSync(outer)

        assertEquals(listOf("log enter outer", "log enter inner", "log leave inner success 1", "log leave outer success 2"), log)
    }

    @Test
    fun `a named effect on a forked fiber is intercepted by the same runtime`() {
        val forked = effect<Int, Nothing> { Effect.success(7).named("child").fork().bind().join().bind() }

        assertEquals(Success(7), runtime(recording("log")).runSync(forked))
        assertEquals(listOf("log enter child", "log leave child success 7"), log)
    }

    @Test
    fun `a named effect is intercepted every time it runs`() {
        val runtime = runtime(recording("log"))
        val named = Effect.success(1).named("op")

        runtime.runSync(named)
        runtime.runSync(named)

        assertEquals(2, log.count { it == "log enter op" })
    }

    @Test
    fun `observing reports the time taken on the runtime clock`() {
        val timings = CopyOnWriteArrayList<Pair<String, Duration>>()
        val timing = Interceptor.observing { operation, elapsed, _ -> timings += operation.name to elapsed }
        val clock = FakeClock()

        runtime(timing, clock = clock).runSync(Effect.sleep(3.seconds).named("slow"))

        assertEquals(listOf("slow" to 3.seconds), timings)
    }

    @Test
    fun `observing reports a failure with its exit`() {
        val exits = CopyOnWriteArrayList<Exit<Any?, Any?>>()
        val observing = Interceptor.observing { _, _, exit -> exits += exit }

        val result = runtime(observing).runSync(Effect.fail(Declined).named("refused"))

        assertEquals(Failure(Declined), result)
        assertEquals(listOf<Any?>(Declined), assertIs<Exit.Failure<Any?>>(exits.single()).cause.failures)
    }

    @Test
    fun `an interceptor written by hand can change how the effect runs`() {
        val impatient = object : Interceptor {
            override fun <A, E> intercept(operation: Operation, effect: Effect<A, E>): Effect<A, E> =
                effect.timeoutOrElse(1.seconds) { Effect.die(IllegalStateException("${operation.name} took too long")) }
        }

        val exit = runtime(impatient, clock = FakeClock()).runExit(Effect.never.named("stuck"))

        assertEquals(listOf("stuck took too long"), assertIs<Exit.Failure<Nothing>>(exit).cause.defects.map { it.message })
    }

    @Test
    fun `a throw from an interceptor is a defect of the named effect`() {
        val faulty = Interceptor.observing { _, _, _ -> throw IllegalStateException("the log is full") }

        val exit = runtime(faulty).runExit(Effect.success(1).named("op"))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.defects.any { it.message == "the log is full" })
    }

    @Test
    fun `an annotation made inside a named effect is seen when it ends`() {
        val seen = CopyOnWriteArrayList<Map<String, Any>>()
        val capturing = Interceptor.around { operation -> { _ -> seen += operation.attributes } }
        val saving = effect<Int, Nothing> {
            Effect.annotate("order" to "o-7", "lines" to 3).bind()
            7
        }

        runtime(capturing).runSync(saving.named("orders.save", "customer" to "c-1"))

        assertEquals(listOf(mapOf<String, Any>("customer" to "c-1", "order" to "o-7", "lines" to 3)), seen.toList())
    }

    @Test
    fun `an annotation goes to the innermost named effect`() {
        val seen = CopyOnWriteArrayList<Pair<String, Map<String, Any>>>()
        val capturing = Interceptor.around { operation -> { _ -> seen += operation.name to operation.attributes } }
        val inner = Effect.annotate("depth" to "inner").named("inner")
        val outer = inner.andThen(Effect.annotate("depth" to "outer")).named("outer")

        runtime(capturing).runSync(outer)

        assertEquals(listOf("inner" to mapOf<String, Any>("depth" to "inner"), "outer" to mapOf<String, Any>("depth" to "outer")), seen.toList())
    }

    @Test
    fun `a fiber forked inside a named effect annotates that effect`() {
        val seen = CopyOnWriteArrayList<Map<String, Any>>()
        val capturing = Interceptor.around { operation -> { _ -> seen += operation.attributes } }
        val forking = effect<Unit, Nothing> { Effect.annotate("from" to "child").fork().bind().join().bind() }

        runtime(capturing).runSync(forking.named("parent"))

        assertEquals(listOf(mapOf<String, Any>("from" to "child")), seen.toList())
    }

    @Test
    fun `an annotation outside any named effect does nothing`() {
        assertEquals(Success(Unit), runtime(recording("log")).runSync(Effect.annotate("lost" to true)))
        assertEquals(Success(Unit), runtime().runSync(Effect.annotate("lost" to true).named("no interceptors")))
        assertEquals(emptyList(), log)
    }

    @Test
    fun `each run of a named effect has its own attributes`() {
        val seen = CopyOnWriteArrayList<Map<String, Any>>()
        val capturing = Interceptor.around { operation -> { _ -> seen += operation.attributes } }
        val runtime = runtime(capturing)
        var run = 0
        val counted = Effect.defer { Effect.annotate("run" to ++run) }.named("counted")

        runtime.runSync(counted)
        runtime.runSync(counted)

        assertEquals(listOf(mapOf<String, Any>("run" to 1), mapOf<String, Any>("run" to 2)), seen.toList())
    }

    @Test
    fun `the list given to the runtime is copied`() {
        val interceptors = mutableListOf(recording("first"))
        val runtime = EffectRuntime.create(interceptors = interceptors)
        interceptors += recording("late")

        runtime.runSync(Effect.success(1).named("op"))

        assertEquals(listOf("first enter op", "first leave op success 1"), log)
    }
}
