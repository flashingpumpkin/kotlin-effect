package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.NoneMatched
import io.effectivelabs.effect.NonEmptyList
import io.effectivelabs.effect.Partitioned
import io.effectivelabs.effect.all
import io.effectivelabs.effect.allSuccesses
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.disconnect
import io.effectivelabs.effect.ensuring
import io.effectivelabs.effect.every
import io.effectivelabs.effect.exists
import io.effectivelabs.effect.filter
import io.effectivelabs.effect.findFirst
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.forEachDiscard
import io.effectivelabs.effect.iterate
import io.effectivelabs.effect.loop
import io.effectivelabs.effect.partition
import io.effectivelabs.effect.race
import io.effectivelabs.effect.raceAll
import io.effectivelabs.effect.raceFirst
import io.effectivelabs.effect.reduce
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.validate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class ConcurrencyDocs {
    sealed interface StockError {
        data class UnknownSku(val sku: String) : StockError
        data class OutOfStock(val sku: String) : StockError
        data class Unavailable(val source: String) : StockError
    }

    private val runtime = EffectRuntime.create()

    private val stock = mapOf("kettle" to 4, "toaster" to 0, "grill" to 2)

    private fun onHand(sku: String): Effect<Int, StockError> =
        Effect.fromNullable(stock[sku]) { StockError.UnknownSku(sku) }

    @Test
    fun `concurrency decides how many effects run at once`() {
        val testRuntime = TestRuntime.create()
        val lookups = listOf("kettle", "toaster", "grill", "lamp").map { sku -> Effect.sleep(1.seconds).map { sku.length } }

        testRuntime.runSync(Effect.all(lookups, Concurrency.Sequential))
        assertEquals(4.seconds, testRuntime.clock.elapsed())

        testRuntime.runSync(Effect.all(lookups, Concurrency.bounded(2)))
        assertEquals(6.seconds, testRuntime.clock.elapsed())

        testRuntime.runSync(Effect.all(lookups, Concurrency.Unbounded))
        assertEquals(7.seconds, testRuntime.clock.elapsed())
    }

    @Test
    fun `bounded needs at least one permit`() {
        val four = Concurrency.bounded(4)

        assertEquals(4, assertIs<Concurrency.Bounded>(four).permits)
        assertFailsWith<IllegalArgumentException> { Concurrency.bounded(0) }
    }

    @Test
    fun `all collects values in input order`() {
        val counts = Effect.all(listOf(onHand("kettle"), onHand("toaster"), onHand("grill")), Concurrency.Unbounded)

        assertEquals(Success(listOf(4, 0, 2)), runtime.runSync(counts))
    }

    @Test
    fun `all over unlike effects`() {
        val customer: Effect<String, StockError> = Effect.success("Ada")
        val count: Effect<Int, StockError> = onHand("kettle")
        val express: Effect<Boolean, StockError> = Effect.success(true)

        val pair = Effect.all(customer, count, concurrency = Concurrency.Unbounded)
        val triple = Effect.all(customer, count, express)
        val summary = Effect.all(customer, count, express) { name, kettles, fast -> "$name: $kettles kettles, express $fast" }

        assertEquals(Success("Ada" to 4), runtime.runSync(pair))
        assertEquals(Success(Triple("Ada", 4, true)), runtime.runSync(triple))
        assertEquals(Success("Ada: 4 kettles, express true"), runtime.runSync(summary))
    }

    @Test
    fun `forEach runs an effect per item`() {
        val counts = Effect.forEach(listOf("kettle", "grill"), Concurrency.bounded(2)) { onHand(it) }
        val unknown = Effect.forEach(listOf("kettle", "lamp", "fan")) { onHand(it) }

        assertEquals(Success(listOf(4, 2)), runtime.runSync(counts))
        assertEquals(Failure(StockError.UnknownSku("lamp")), runtime.runSync(unknown))
    }

    @Test
    fun `forEachDiscard keeps no values`() {
        val sent = CopyOnWriteArrayList<String>()

        val notify: Effect<Unit, Nothing> =
            Effect.forEachDiscard(listOf("ada@example.com", "alan@example.com"), Concurrency.Unbounded) { to ->
                Effect.sync { sent.add(to) }
            }

        assertEquals(Success(Unit), runtime.runSync(notify))
        assertEquals(setOf("ada@example.com", "alan@example.com"), sent.toSet())
    }

    @Test
    fun `the first failure interrupts the other branches`() {
        val released = CopyOnWriteArrayList<String>()

        val program = Deferred.make<Unit, Nothing>().flatMap { holding ->
            val hold = holding.succeed(Unit).andThen(Effect.never).ensuring(Effect.sync { released.add("toaster hold") })
            val refuse = holding.await().andThen(Effect.fail(StockError.OutOfStock("kettle")))
            Effect.all(listOf(hold, refuse), Concurrency.Unbounded)
        }

        assertEquals(Failure(StockError.OutOfStock("kettle")), runtime.runSync(program))
        assertEquals(listOf("toaster hold"), released.toList())
    }

    @Test
    fun `allSuccesses keeps the successes`() {
        val known = Effect.allSuccesses(listOf(onHand("kettle"), onHand("lamp"), onHand("grill")))

        assertEquals(Success(listOf(4, 2)), runtime.runSync(known))
    }

    @Test
    fun `partition splits successes from failures`() {
        val split: Effect<Partitioned<Int, StockError>, Nothing> =
            Effect.partition(listOf("kettle", "lamp", "grill", "fan"), Concurrency.Unbounded) { onHand(it) }

        val outcome = Partitioned(listOf(4, 2), listOf(StockError.UnknownSku("lamp"), StockError.UnknownSku("fan")))
        assertEquals(Success(outcome), runtime.runSync(split))
    }

    @Test
    fun `validate collects every error`() {
        val counts = Effect.validate(listOf("kettle", "lamp", "fan")) { onHand(it) }
        val line = Effect.validate(onHand("kettle"), onHand("lamp"), onHand("fan")) { kettles, lamps, fans ->
            kettles + lamps + fans
        }

        val errors = NonEmptyList.of(StockError.UnknownSku("lamp"), StockError.UnknownSku("fan"))
        assertEquals(Failure(errors), runtime.runSync(counts))
        assertEquals(Failure(errors), runtime.runSync(line))
    }

    @Test
    fun `reduce folds with an effect`() {
        val total = Effect.reduce(listOf("kettle", "toaster", "grill"), 0) { sum, sku -> onHand(sku).map { sum + it } }

        assertEquals(Success(6), runtime.runSync(total))
    }

    @Test
    fun `filter keeps items whose predicate holds`() {
        val inStock = Effect.filter(listOf("kettle", "toaster", "grill")) { sku -> onHand(sku).map { it > 0 } }

        assertEquals(Success(listOf("kettle", "grill")), runtime.runSync(inStock))
    }

    @Test
    fun `exists and every`() {
        val skus = listOf("kettle", "toaster", "grill")

        val anyEmpty = Effect.exists(skus) { sku -> onHand(sku).map { it == 0 } }
        val allKnown = Effect.every(skus) { sku -> onHand(sku).map { it >= 0 } }

        assertEquals(Success(true), runtime.runSync(anyEmpty))
        assertEquals(Success(true), runtime.runSync(allKnown))
    }

    @Test
    fun `findFirst stops at the first match`() {
        val skus = listOf("toaster", "grill", "kettle")

        val firstInStock = Effect.findFirst(skus) { sku -> onHand(sku).map { it > 0 } }
        val firstPlentiful = Effect.findFirst(skus) { sku -> onHand(sku).map { it > 10 } }

        assertEquals(Success(Success("grill")), runtime.runSync(firstInStock))
        assertEquals(Success(Failure(NoneMatched)), runtime.runSync(firstPlentiful))
    }

    @Test
    fun `iterate runs a body while a condition holds`() {
        val restocked = Effect.iterate(0, { it < 10 }) { level -> Effect.sync { level + 4 } }

        assertEquals(Success(12), runtime.runSync(restocked))
    }

    @Test
    fun `loop collects a value per state`() {
        val pages = Effect.loop(0, { it < 3 }, { it + 1 }) { page -> Effect.success("page $page") }

        assertEquals(Success(listOf("page 0", "page 1", "page 2")), runtime.runSync(pages))
    }

    @Test
    fun `race succeeds with the first success`() {
        val testRuntime = TestRuntime.create()
        val cache: Effect<Int, StockError> = Effect.fail(StockError.Unavailable("cache"))
        val database: Effect<Int, StockError> = Effect.sleep(2.seconds).map { 4 }
        val warehouse: Effect<Int, StockError> = Effect.sleep(5.seconds).map { 4 }

        assertEquals(Success(4), testRuntime.runSync(cache.race(database)))
        assertEquals(2.seconds, testRuntime.clock.elapsed())

        assertEquals(Success(4), testRuntime.runSync(Effect.raceAll(listOf(cache, warehouse, database))))
        assertEquals(4.seconds, testRuntime.clock.elapsed())
    }

    @Test
    fun `race fails only when every contender fails`() {
        val cache: Effect<Int, StockError> = Effect.fail(StockError.Unavailable("cache"))
        val database: Effect<Int, StockError> = Effect.fail(StockError.Unavailable("database"))

        val exit = runtime.runExit(cache.race(database))

        val failures = (exit as Exit.Failure).cause.failures
        assertEquals(setOf(StockError.Unavailable("cache"), StockError.Unavailable("database")), failures.toSet())
    }

    @Test
    fun `raceFirst ends with the first to complete`() {
        val testRuntime = TestRuntime.create()
        val cache: Effect<Int, StockError> = Effect.sleep(1.seconds).andThen(Effect.fail(StockError.Unavailable("cache")))
        val database: Effect<Int, StockError> = Effect.sleep(2.seconds).map { 4 }

        assertEquals(Failure(StockError.Unavailable("cache")), testRuntime.runSync(cache.raceFirst(database)))
        assertEquals(1.seconds, testRuntime.clock.elapsed())
    }

    @Test
    fun `disconnect lets the loser clean up in the background`() {
        val testRuntime = TestRuntime.create()
        val cache = Effect.sleep(1.seconds).map { 4 }
        val slowToStop = Effect.never.ensuring(Effect.sleep(10.seconds))

        testRuntime.runSync(cache.race(slowToStop))
        assertEquals(11.seconds, testRuntime.clock.elapsed())

        testRuntime.runSync(cache.race(slowToStop.disconnect()))
        assertEquals(12.seconds, testRuntime.clock.elapsed())
    }
}
