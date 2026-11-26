package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FailureReporter
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.Latch
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.and
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.durable.InMemoryQueueStore
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.named
import io.effectivelabs.effect.retry
import io.effectivelabs.effect.test.QueueStoreContract
import io.effectivelabs.effect.test.TestClock
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectFailure
import io.effectivelabs.effect.test.expectSuccess
import io.effectivelabs.effect.timeout
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TestingDocs {
    data object TimedOut

    data object Unavailable

    data class OutOfStock(val sku: String)

    @Test
    fun `a test runtime`() {
        val operations = CopyOnWriteArrayList<String>()
        val runtime = TestRuntime.create(
            seed = 42,
            executor = FiberExecutor.virtualThreads(),
            interceptors = listOf(Interceptor.observing { operation, _, _ -> operations += operation.name }),
            reporters = listOf(FailureReporter { }),
        )

        val result = runtime.runSync(Effect.sleep(1.hours).andThen(Effect.success("shipped")).named("orders.ship"))

        assertEquals(Success("shipped"), result)
        assertEquals(listOf("orders.ship"), operations)
        assertEquals(1.hours, runtime.clock.elapsed())
    }

    @Test
    fun `time moves by itself while runSync waits`() {
        val runtime = TestRuntime.create()

        val woke = runtime.runSync(Effect.sleep(2.hours).andThen(Effect.now()))

        assertEquals(Success(Instant.parse("1970-01-01T02:00:00Z")), woke)
        assertEquals(2.hours, runtime.clock.elapsed())
    }

    @Test
    fun `setTime moves the clock to an instant`() {
        val runtime = TestRuntime.create()

        runtime.clock.setTime(Instant.parse("2026-11-26T09:00:00Z"))

        assertEquals(Success(Instant.parse("2026-11-26T09:00:00Z")), runtime.runSync(Effect.now()))
    }

    @Test
    fun `step by step with runFork and adjust`() {
        val runtime = TestRuntime.create()
        val clock: TestClock = runtime.clock
        val sent = CopyOnWriteArrayList<String>()

        runtime.runFork(Effect.sleep(10.minutes).andThen(Effect.sync { sent += "basket reminder" }))
        clock.adjust(9.minutes)
        val pending = clock.sleeps()
        val before = sent.toList()
        clock.adjust(1.minutes)

        assertEquals(listOf(Instant.parse("1970-01-01T00:10:00Z")), pending)
        assertEquals(emptyList(), before)
        assertEquals(listOf("basket reminder"), sent)
    }

    @Test
    fun `expectSuccess and expectFailure`() {
        val runtime = TestRuntime.create()

        val stock = expectSuccess(runtime.runSync(Effect.success(12)))
        val error = expectFailure(runtime.runSync(Effect.fail(OutOfStock("kettle"))))

        assertEquals(12, stock)
        assertEquals(OutOfStock("kettle"), error)
        assertFailsWith<AssertionError> { expectSuccess(runtime.runSync(Effect.fail(OutOfStock("kettle")))) }
    }

    @Test
    fun `a seed repeats the same draws`() {
        val pickWarehouse: Effect<Int, Nothing> = Effect.random { it.nextBetween(1, 100) }

        val first = TestRuntime.create(seed = 42).runSync(pickWarehouse)
        val second = TestRuntime.create(seed = 42).runSync(pickWarehouse)

        assertEquals(first, second)
    }

    @Test
    fun `a timeout without waiting`() {
        val runtime = TestRuntime.create()
        val slowCarrier: Effect<String, TimedOut> = Effect.sleep(1.minutes).andThen(Effect.success("label"))

        val result = runtime.runSync(slowCarrier.timeout(5.seconds) { TimedOut })

        assertEquals(Failure(TimedOut), result)
        assertEquals(5.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `a retry backoff without waiting`() {
        val runtime = TestRuntime.create()
        val attempts = CopyOnWriteArrayList<Instant>()
        val charge = Effect.now().map { attempts += it }.andThen(Effect.fail(Unavailable))

        val result = runtime.runSync(charge.retry(Schedule.exponential(1.seconds) and Schedule.recurs(3)))

        assertEquals(Failure(Unavailable), result)
        assertEquals(listOf(0L, 1L, 3L, 7L), attempts.map { it.epochSecond })
        assertEquals(7.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `a fiber released by a latch resumes at the right time`() {
        val runtime = TestRuntime.create()

        val opened = effect<Instant, Nothing> {
            val latch = Latch.make().bind()
            Effect.sleep(1.seconds).andThen(latch.open()).andThen(Effect.sleep(1.seconds)).fork().bind()
            latch.await().bind()
            Effect.now().bind()
        }

        assertEquals(Success(Instant.parse("1970-01-01T00:00:01Z")), runtime.runSync(opened))
    }

    @Test
    fun `a queue store keeps the contract`() {
        EffectRuntime.create().use { runtime ->
            QueueStoreContract.verify(runtime) { InMemoryQueueStore() }
        }
    }
}
