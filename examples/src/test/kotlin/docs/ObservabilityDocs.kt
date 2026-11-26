package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Cause
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.FailureReporter
import io.effectivelabs.effect.FiberFailure
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.Operation
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.annotate
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.named
import io.effectivelabs.effect.reported
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.timeoutOrElse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ObservabilityDocs {
    data object Declined

    class Deadline(private val limit: Duration) : Interceptor {
        override fun <A, E> intercept(operation: Operation, effect: Effect<A, E>): Effect<A, E> =
            if (!operation.name.startsWith("http.")) effect
            else effect.timeoutOrElse(limit) { Effect.die(TimeoutException("${operation.name} took longer than $limit")) }
    }

    class CollectingReporter : FailureReporter {
        val causes = CopyOnWriteArrayList<Cause<Any?>>()

        override fun report(cause: Cause<Any?>) {
            causes += cause
        }

        fun defects(): List<String?> = causes.flatMap { it.defects }.map { it.message }
    }

    private fun reserveStock(sku: String): Effect<Int, Nothing> =
        Effect.sleep(200.milliseconds).andThen(Effect.success(3)).named("stock.reserve", "sku" to sku)

    @Test
    fun `named marks an operation`() {
        val reserve: Effect<Int, Nothing> = Effect.success(3).named("stock.reserve", "sku" to "kettle")

        val plain = EffectRuntime.create()

        assertEquals(Success(3), plain.runSync(reserve))
    }

    @Test
    fun `observing sees the name the time and the exit`() {
        val seen = CopyOnWriteArrayList<Triple<String, Duration, Exit<Any?, Any?>>>()
        val timing = Interceptor.observing { operation, elapsed, exit -> seen += Triple(operation.name, elapsed, exit) }
        val runtime = TestRuntime.create(interceptors = listOf(timing))

        runtime.runSync(reserveStock("kettle"))

        assertEquals(Triple("stock.reserve", 200.milliseconds, Exit.Success(3)), seen.single())
    }

    @Test
    fun `around opens and closes on the fiber thread`() {
        val log = CopyOnWriteArrayList<String>()
        val logging = Interceptor.around { operation ->
            log += "enter ${operation.name} ${operation.attributes}"
            { exit -> log += "leave ${operation.name} ${exit is Exit.Success}" }
        }
        val runtime = TestRuntime.create(interceptors = listOf(logging))

        runtime.runSync(Effect.fail(Declined).named("payments.charge", "order" to "o-7"))

        assertEquals(listOf("enter payments.charge {order=o-7}", "leave payments.charge false"), log)
    }

    @Test
    fun `the first interceptor is the outermost`() {
        val log = CopyOnWriteArrayList<String>()
        fun labelled(label: String) = Interceptor.around { operation ->
            log += "$label enters ${operation.name}"
            { _ -> log += "$label leaves ${operation.name}" }
        }
        val runtime = TestRuntime.create(interceptors = listOf(labelled("tracing"), labelled("logging")))

        runtime.runSync(reserveStock("kettle").named("checkout"))

        assertEquals(
            listOf(
                "tracing enters checkout", "logging enters checkout",
                "tracing enters stock.reserve", "logging enters stock.reserve",
                "logging leaves stock.reserve", "tracing leaves stock.reserve",
                "logging leaves checkout", "tracing leaves checkout",
            ),
            log,
        )
    }

    @Test
    fun `an interceptor that changes how the effect runs`() {
        val runtime = TestRuntime.create(interceptors = listOf(Deadline(2.seconds)))
        val rates: Effect<Int, Nothing> = Effect.never.named("http.exchange-rates")

        val exit = runtime.runExit(rates)

        val defect = assertIs<Exit.Failure<Nothing>>(exit).cause.defects.single()
        assertEquals("http.exchange-rates took longer than 2s", defect.message)
        assertEquals(2.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `annotate adds attributes to the running operation`() {
        val seen = CopyOnWriteArrayList<Map<String, Any>>()
        val runtime = TestRuntime.create(interceptors = listOf(Interceptor.observing { operation, _, _ -> seen += operation.attributes }))

        val place = effect<String, Nothing> {
            val id = Effect.success("o-7").bind()
            Effect.annotate("order" to id).bind()
            id
        }.named("orders.place", "customer" to "c-1")
        runtime.runSync(place)

        assertEquals(listOf(mapOf<String, Any>("customer" to "c-1", "order" to "o-7")), seen)
    }

    @Test
    fun `a throw from an interceptor is a defect of the named effect`() {
        val broken = Interceptor.observing { _, _, _ -> error("the metrics registry is closed") }
        val runtime = TestRuntime.create(interceptors = listOf(broken))

        val exit = runtime.runExit(Effect.success(3).named("stock.count"))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasDies())
    }

    @Test
    fun `a defect on a forked fiber is reported`() {
        val reporter = CollectingReporter()
        val runtime = EffectRuntime.create(reporters = listOf(reporter))

        val fiber = runtime.runFork(Effect.die(IllegalStateException("the stock feed closed")))
        runtime.runSync(fiber.await())

        assertEquals(listOf("the stock feed closed"), reporter.defects())
    }

    @Test
    fun `a defect on a daemon fiber is reported`() {
        val reporter = CollectingReporter()
        val runtime = EffectRuntime.create(reporters = listOf(reporter))

        runtime.runSync(
            effect<Unit, Nothing> {
                val daemon = Effect.die(IllegalStateException("the refresher died")).forkDaemon().bind()
                daemon.await().bind()
            },
        )

        assertEquals(listOf("the refresher died"), reporter.defects())
    }

    @Test
    fun `a defect behind a future is reported`() {
        val reporter = CollectingReporter()
        val runtime = EffectRuntime.create(reporters = listOf(reporter))

        val future = runtime.runFuture(Effect.die(IllegalStateException("nobody read the future")))
        runCatching { future.get() }

        assertEquals(listOf("nobody read the future"), reporter.defects())
    }

    @Test
    fun `what the caller sees is not reported`() {
        val reporter = CollectingReporter()
        val runtime = EffectRuntime.create(reporters = listOf(reporter))

        assertFailsWith<FiberFailure> { runtime.runSync(Effect.die(IllegalStateException("the caller has it"))) }
        runtime.runSync(runtime.runFork(Effect.fail(Declined)).await())

        assertEquals(emptyList(), reporter.causes)
    }

    @Test
    fun `reported marks an effect whose failure must be seen`() {
        val reporter = CollectingReporter()
        val runtime = EffectRuntime.create(reporters = listOf(reporter))

        val result = runtime.runSync(Effect.fail(Declined).reported())

        assertEquals(Failure(Declined), result)
        assertEquals(listOf<Any?>(Declined), reporter.causes.single().failures)
    }
}
