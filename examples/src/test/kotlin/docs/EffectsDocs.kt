package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.FiberFailure
import io.effectivelabs.effect.test.TestRuntime
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class EffectsDocs {
    data class NotFound(val id: String)

    sealed interface ParseError {
        data class NotANumber(val text: String) : ParseError
    }

    private val runtime = EffectRuntime.create()

    @Test
    fun `an effect is a description`() {
        val counter = AtomicInteger()
        val increment: Effect<Int, Nothing> = Effect.sync { counter.incrementAndGet() }

        assertEquals(0, counter.get())

        runtime.runSync(increment)
        runtime.runSync(increment)

        assertEquals(2, counter.get())
    }

    @Test
    fun `success and fail`() {
        val found: Effect<String, Nothing> = Effect.success("kettle")
        val missing: Effect<Nothing, NotFound> = Effect.fail(NotFound("sku-9"))

        assertEquals(Success("kettle"), runtime.runSync(found))
        assertEquals(Failure(NotFound("sku-9")), runtime.runSync(missing))
    }

    @Test
    fun `unit and never`() {
        val nothingToDo: Effect<Unit, Nothing> = Effect.unit
        val waitsForEver: Effect<Nothing, Nothing> = Effect.never

        assertEquals(Success(Unit), runtime.runSync(nothingToDo))
        assertIs<Effect<Nothing, Nothing>>(waitsForEver)
    }

    @Test
    fun `die is a defect`() {
        val broken: Effect<Nothing, Nothing> = Effect.die(IllegalStateException("the cache is corrupt"))

        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(broken) }

        assertEquals("the cache is corrupt", thrown.cause?.message)
    }

    @Test
    fun `sync wraps code that cannot fail`() {
        val length: Effect<Int, Nothing> = Effect.sync { "kettle".length }
        val bug: Effect<Int, Nothing> = Effect.sync { "kettle".toInt() }

        assertEquals(Success(6), runtime.runSync(length))
        assertTrue(assertIs<Exit.Failure<Nothing>>(runtime.runExit(bug)).cause.hasDies())
    }

    @Test
    fun `attempt turns a throw into a typed error`() {
        fun parse(text: String): Effect<Int, ParseError> =
            Effect.attempt({ ParseError.NotANumber(text) }) { text.toInt() }

        assertEquals(Success(42), runtime.runSync(parse("42")))
        assertEquals(Failure(ParseError.NotANumber("forty-two")), runtime.runSync(parse("forty-two")))
    }

    @Test
    fun `attempt without a mapping keeps the throwable`() {
        val parsed: Effect<Int, Throwable> = Effect.attempt { "forty-two".toInt() }

        val error = (runtime.runSync(parsed) as Failure).reason

        assertIs<NumberFormatException>(error)
    }

    @Test
    fun `defer builds the effect when it runs`() {
        var stock = 1
        val reserve: Effect<String, NotFound> =
            Effect.defer { if (stock > 0) Effect.success("reserved") else Effect.fail(NotFound("kettle")) }

        val first = runtime.runSync(reserve)
        stock = 0
        val second = runtime.runSync(reserve)

        assertEquals(Success("reserved"), first)
        assertEquals(Failure(NotFound("kettle")), second)
    }

    @Test
    fun `fromResult lifts a result`() {
        val parsed: Result<Int, ParseError> = Success(42)
        val refused: Result<Int, ParseError> = Failure(ParseError.NotANumber("x"))

        assertEquals(Success(42), runtime.runSync(Effect.fromResult(parsed)))
        assertEquals(Failure(ParseError.NotANumber("x")), runtime.runSync(Effect.fromResult(refused)))
    }

    @Test
    fun `fromNullable turns a missing value into an error`() {
        val prices = mapOf("kettle" to 2_500)

        val known = Effect.fromNullable(prices["kettle"]) { NotFound("kettle") }
        val unknown = Effect.fromNullable(prices["toaster"]) { NotFound("toaster") }

        assertEquals(Success(2_500), runtime.runSync(known))
        assertEquals(Failure(NotFound("toaster")), runtime.runSync(unknown))
    }

    @Test
    fun `done replays an exit`() {
        val earlier: Exit<Int, NotFound> = runtime.runExit(Effect.fail(NotFound("kettle")))

        val replayed: Effect<Int, NotFound> = Effect.done(earlier)

        assertEquals(Failure(NotFound("kettle")), runtime.runSync(replayed))
    }

    @Test
    fun `failCause fails with a whole cause`() {
        val exit = runtime.runExit(Effect.fail(NotFound("kettle")))
        val cause = assertIs<Exit.Failure<NotFound>>(exit).cause

        val again: Effect<Nothing, NotFound> = Effect.failCause(cause)

        assertEquals(Failure(NotFound("kettle")), runtime.runSync(again))
    }

    @Test
    fun `future waits for a completion stage`() {
        val price: Effect<Int, Nothing> = Effect.future { CompletableFuture.supplyAsync { 2_500 } }

        assertEquals(Success(2_500), runtime.runSync(price))
    }

    @Test
    fun `attemptFuture maps a failed stage to a typed error`() {
        val price: Effect<Int, NotFound> =
            Effect.attemptFuture({ NotFound("kettle") }) { CompletableFuture.failedFuture<Int>(IllegalStateException("404")) }
        val raw: Effect<Int, Throwable> = Effect.attemptFuture { CompletableFuture.completedFuture(2_500) }

        assertEquals(Failure(NotFound("kettle")), runtime.runSync(price))
        assertEquals(Success(2_500), runtime.runSync(raw))
    }

    @Test
    fun `callback adapts an api that calls back`() {
        class PriceFeed {
            fun subscribe(listener: (Int) -> Unit): () -> Unit {
                listener(2_500)
                return { }
            }
        }
        val feed = PriceFeed()

        val firstPrice: Effect<Int, Nothing> = Effect.callback { resume ->
            val unsubscribe = feed.subscribe { price -> resume(Effect.success(price)) }
            Effect.sync { unsubscribe() }
        }

        assertEquals(Success(2_500), runtime.runSync(firstPrice))
    }

    @Test
    fun `sleep waits on the runtime clock`() {
        val testRuntime = TestRuntime.create()

        testRuntime.runSync(Effect.sleep(30.minutes))

        assertEquals(30.minutes, testRuntime.clock.elapsed())
    }

    @Test
    fun `the clock is read through effects`() {
        val testRuntime = TestRuntime.create()
        testRuntime.clock.setTime(Instant.parse("2026-11-25T09:00:00Z"))

        val now = testRuntime.runSync(Effect.now())
        val millis = testRuntime.runSync(Effect.currentTimeMillis())
        val nanos = testRuntime.runSync(Effect.nanoTime())

        assertEquals(Success(Instant.parse("2026-11-25T09:00:00Z")), now)
        assertEquals(Success(1_795_597_200_000), millis)
        assertIs<Success<Long>>(nanos)
    }

    @Test
    fun `randomness comes from the runtime`() {
        val roll: Effect<Int, Nothing> = Effect.random { it.nextBetween(1, 7) }

        val first = TestRuntime.create(seed = 7).runSync(roll)
        val second = TestRuntime.create(seed = 7).runSync(roll)

        assertEquals(first, second)
    }

    @Test
    fun `yieldNow and fiberId`() {
        val polite: Effect<Unit, Nothing> = Effect.yieldNow
        val whoAmI = Effect.fiberId

        assertEquals(Success(Unit), runtime.runSync(polite))
        assertTrue((runtime.runSync(whoAmI) as Success).value.value.startsWith("#"))
    }
}
