package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CacheTest {
    private data class NoPrice(val sku: String)

    private val lookups = ConcurrentHashMap<String, Int>()
    private var failing = emptySet<String>()
    private val clock = FakeClock()
    private val reported = CopyOnWriteArrayList<Cause<Any?>>()
    private val runtime = EffectRuntime.create(clock = clock, reporters = listOf(FailureReporter { reported += it }))

    private fun price(sku: String): Effect<String, NoPrice> = Effect.defer {
        val count = lookups.merge(sku, 1, Int::plus)
        if (sku in failing) Effect.fail(NoPrice(sku)) else Effect.success("$sku#$count")
    }

    private fun priceIn(sku: String, currency: String): Effect<String, NoPrice> = price("$sku in $currency")

    private fun priceFor(sku: String, currency: String, customer: String): Effect<String, NoPrice> = price("$sku in $currency for $customer")

    private fun <A> run(effect: Effect<A, NoPrice>): A = (runtime.runSync(effect) as Success).value

    private fun attempt(effect: Effect<String, NoPrice>): Result<String, NoPrice> = run(effect.result())

    private class BrokenStore : CacheStore<String, String> {
        override fun get(key: String): Effect<CacheLookup<String>, Nothing> = Effect.die(IllegalStateException("the store is down"))
        override fun put(key: String, value: String, timeToLive: Duration): Effect<Unit, Nothing> = Effect.die(IllegalStateException("the store is down"))
        override fun remove(key: String): Effect<Unit, Nothing> = Effect.die(IllegalStateException("the store is down"))
        override fun clear(): Effect<Unit, Nothing> = Effect.die(IllegalStateException("the store is down"))
        override fun size(): Effect<Int, Nothing> = Effect.success(0)
    }

    @Test
    fun `a cache is called as the function it caches and looks each input up once`() {
        val seen = run(
            effect {
                val cachedPrice = ::price.cached(capacity = 10).bind()
                listOf(cachedPrice("kettle").bind(), cachedPrice("kettle").bind(), cachedPrice("toaster").bind())
            },
        )

        assertEquals(listOf("kettle#1", "kettle#1", "toaster#1"), seen)
        assertEquals(mapOf("kettle" to 1, "toaster" to 1), lookups.toMap())
    }

    @Test
    fun `a cache passes where a plain function is expected`() {
        fun total(priceOf: (String) -> Effect<String, NoPrice>): Effect<List<String>, NoPrice> = Effect.forEach(listOf("kettle", "kettle")) { priceOf(it) }

        assertEquals(listOf("kettle#1", "kettle#1"), run(::price.cached(capacity = 10).flatMap { total(it) }))
        assertEquals(listOf("kettle#2", "kettle#3"), run(total(::price)))
    }

    @Test
    fun `a cache made inside an effect is made again each time that effect runs`() {
        val twice = effect<List<String>, NoPrice> {
            val cachedPrice = ::price.cached(capacity = 10).bind()
            listOf(cachedPrice("kettle").bind(), cachedPrice("kettle").bind())
        }

        assertEquals(listOf("kettle#1", "kettle#1"), run(twice))
        assertEquals(listOf("kettle#2", "kettle#2"), run(twice))
    }

    @Test
    fun `two scoped blocks that each make a cache share nothing`() {
        val block: Effect<List<String>, NoPrice> = Effect.scoped {
            val cachedPrice = ::price.cached(capacity = 10).bind()
            listOf(cachedPrice("kettle").bind(), cachedPrice("kettle").bind())
        }

        val both = run(effect { block.bind() + block.bind() })

        assertEquals(listOf("kettle#1", "kettle#1", "kettle#2", "kettle#2"), both)
    }

    @Test
    fun `a cache made once is shared by every run that uses it`() {
        val cachedPrice = run(::price.cached(capacity = 10))

        assertEquals(listOf("kettle#1", "kettle#1"), listOf(run(cachedPrice("kettle")), run(cachedPrice("kettle"))))
        assertEquals(Success(listOf("kettle#1")), runtime.runSync(runtime.runFork(cachedPrice("kettle").map { listOf(it) }).join()))
    }

    @Test
    fun `fibers that ask for one input together share one lookup`() {
        val asked = effect<List<String>, NoPrice> {
            val gate = Deferred.make<Unit, Nothing>().bind()
            val started = Deferred.make<Unit, Nothing>().bind()
            val slow = Effect.cached(capacity = 10) { sku: String -> started.succeed(Unit).andThen(gate.await()).andThen(price(sku)) }.bind()
            val fibers = Effect.forEach((1..20).toList()) { slow("kettle").fork() }.bind()
            started.await().bind()
            gate.succeed(Unit).bind()
            Effect.forEach(fibers) { it.join() }.bind()
        }

        assertEquals(List(20) { "kettle#1" }, run(asked))
        assertEquals(1, lookups["kettle"])
    }

    @Test
    fun `an outcome is looked up again once it has outlived its time`() {
        val cachedPrice = run(::price.cachedWithTTL(capacity = 10, timeToLive = 5.minutes))
        run(cachedPrice("kettle"))

        clock.advance(4.minutes)
        val stillFresh = run(cachedPrice("kettle"))
        clock.advance(1.minutes)
        val expired = run(cachedPrice("kettle"))

        assertEquals(listOf("kettle#1", "kettle#2"), listOf(stillFresh, expired))
    }

    @Test
    fun `a failed lookup is kept and returned without another lookup`() {
        val cachedPrice = run(::price.cached(capacity = 10))
        failing = setOf("kettle")

        val first = attempt(cachedPrice("kettle"))
        failing = emptySet()
        val second = attempt(cachedPrice("kettle"))

        assertEquals(listOf<Result<String, NoPrice>>(Failure(NoPrice("kettle")), Failure(NoPrice("kettle"))), listOf(first, second))
        assertEquals(1, lookups["kettle"])
        assertEquals(true, run(cachedPrice.contains("kettle")))
    }

    @Test
    fun `the time to live can depend on the outcome, so a failure is tried again sooner`() {
        val cachedPrice = run(::price.cachedWithTTL(capacity = 10) { exit -> if (exit is Exit.Success) 5.minutes else 10.seconds })
        failing = setOf("kettle")
        val failed = attempt(cachedPrice("kettle"))
        failing = emptySet()

        clock.advance(9.seconds)
        val stillFailed = attempt(cachedPrice("kettle"))
        clock.advance(1.seconds)
        val recovered = attempt(cachedPrice("kettle"))
        clock.advance(1.minutes)
        val kept = attempt(cachedPrice("kettle"))

        assertEquals(listOf<Result<String, NoPrice>>(Failure(NoPrice("kettle")), Failure(NoPrice("kettle"))), listOf(failed, stillFailed))
        assertEquals(listOf<Result<String, NoPrice>>(Success("kettle#2"), Success("kettle#2")), listOf(recovered, kept))
    }

    @Test
    fun `a defect of the lookup is kept as well`() {
        val calls = AtomicInteger()
        val broken = run(Effect.cached<String, String, NoPrice>(capacity = 10) { Effect.sync { error("bug ${calls.incrementAndGet()}") } })

        val exits = listOf(runtime.runExit(broken("kettle")), runtime.runExit(broken("kettle")))

        assertEquals(listOf("bug 1", "bug 1"), exits.flatMap { assertIs<Exit.Failure<NoPrice>>(it).cause.defects }.map { it.message })
    }

    @Test
    fun `an interrupted lookup is not kept`() {
        val calls = AtomicInteger()
        val afterInterrupt = effect<String, NoPrice> {
            val started = Deferred.make<Unit, Nothing>().bind()
            val cachedPrice = Effect.cached(capacity = 10) { sku: String ->
                Effect.defer { if (calls.incrementAndGet() == 1) started.succeed(Unit).andThen(Effect.never) else price(sku) }
            }.bind()
            val fiber = cachedPrice("kettle").fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
            cachedPrice("kettle").bind()
        }

        assertEquals("kettle#1", run(afterInterrupt))
        assertEquals(2, calls.get())
    }

    @Test
    fun `the input used longest ago is dropped when the cache is full`() {
        val cachedPrice = run(::price.cached(capacity = 2))
        run(cachedPrice("kettle"))
        run(cachedPrice("toaster"))
        run(cachedPrice("kettle"))

        run(cachedPrice("grinder"))

        assertEquals(2, run(cachedPrice.size()))
        assertEquals(listOf("kettle#1", "toaster#2"), listOf(run(cachedPrice("kettle")), run(cachedPrice("toaster"))))
    }

    @Test
    fun `invalidate forgets one input and invalidateAll forgets them all`() {
        val cachedPrice = run(::price.cached(capacity = 10))
        run(cachedPrice("kettle"))
        run(cachedPrice("toaster"))

        run(cachedPrice.invalidate("kettle"))
        val kettle = run(cachedPrice("kettle"))
        val toaster = run(cachedPrice("toaster"))
        run(cachedPrice.invalidateAll())

        assertEquals(listOf("kettle#2", "toaster#1"), listOf(kettle, toaster))
        assertEquals(0, run(cachedPrice.size()))
        assertEquals(false, run(cachedPrice.contains("kettle")))
    }

    @Test
    fun `invalidate forgets a failure that was kept`() {
        val cachedPrice = run(::price.cached(capacity = 10))
        failing = setOf("kettle")
        attempt(cachedPrice("kettle"))
        failing = emptySet()

        run(cachedPrice.invalidate("kettle"))

        assertEquals(Success("kettle#2"), attempt(cachedPrice("kettle")))
    }

    @Test
    fun `refresh replaces the value when the lookup succeeds and keeps the old one when it fails`() {
        val cachedPrice = run(::price.cached(capacity = 10))
        run(cachedPrice("kettle"))

        val refreshed = attempt(cachedPrice.refresh("kettle"))
        failing = setOf("kettle")
        val failedRefresh = attempt(cachedPrice.refresh("kettle"))

        assertEquals(listOf<Result<String, NoPrice>>(Success("kettle#2"), Failure(NoPrice("kettle"))), listOf(refreshed, failedRefresh))
        assertEquals("kettle#2", run(cachedPrice("kettle")))
    }

    @Test
    fun `set keeps a value without a lookup and it expires like any other`() {
        val cachedPrice = run(::price.cachedWithTTL(capacity = 10, timeToLive = 5.minutes))

        run(cachedPrice.set("kettle", "given"))
        val given = run(cachedPrice("kettle"))
        clock.advance(5.minutes)
        val lookedUp = run(cachedPrice("kettle"))

        assertEquals(listOf("given", "kettle#1"), listOf(given, lookedUp))
    }

    @Test
    fun `inputs that share a key share one outcome`() {
        val cachedPrice = run(Effect.cached(capacity = 10, key = { sku: String -> sku.lowercase() }) { sku: String -> price(sku) })

        val seen = listOf(run(cachedPrice("Kettle")), run(cachedPrice("KETTLE")), run(cachedPrice("toaster")))

        assertEquals(listOf("Kettle#1", "Kettle#1", "toaster#1"), seen)
        assertEquals(true, run(cachedPrice.contains("kettle")))
    }

    @Test
    fun `a function of two inputs is cached by both`() {
        val cachedPrice = run(::priceIn.cachedWithTTL(capacity = 10, timeToLive = 5.minutes))

        val seen = listOf(run(cachedPrice("kettle", "GBP")), run(cachedPrice("kettle", "GBP")), run(cachedPrice("kettle", "EUR")))
        run(cachedPrice.invalidate("kettle", "GBP"))
        run(cachedPrice.set("kettle", "EUR", "given"))

        assertEquals(listOf("kettle in GBP#1", "kettle in GBP#1", "kettle in EUR#1"), seen)
        assertEquals(listOf(false, true), listOf(run(cachedPrice.contains("kettle", "GBP")), run(cachedPrice.contains("kettle", "EUR"))))
        assertEquals(listOf("kettle in GBP#2", "given"), listOf(run(cachedPrice.refresh("kettle", "GBP")), run(cachedPrice.get("kettle", "EUR"))))
        assertEquals(2, run(cachedPrice.size()))
    }

    @Test
    fun `a function of two inputs can be keyed by one of them`() {
        val cachedPrice = run(Effect.cached(capacity = 10, key = { sku: String, _: String -> sku }) { sku: String, currency: String -> priceIn(sku, currency) })

        assertEquals(listOf("kettle in GBP#1", "kettle in GBP#1"), listOf(run(cachedPrice("kettle", "GBP")), run(cachedPrice("kettle", "EUR"))))
    }

    @Test
    fun `a function of three inputs is cached by all three`() {
        val cachedPrice = run(::priceFor.cached(capacity = 10))

        val seen = listOf(run(cachedPrice("kettle", "GBP", "ada")), run(cachedPrice("kettle", "GBP", "ada")), run(cachedPrice("kettle", "GBP", "bob")))
        run(cachedPrice.invalidateAll())

        assertEquals(listOf("kettle in GBP for ada#1", "kettle in GBP for ada#1", "kettle in GBP for bob#1"), seen)
        assertEquals(0, run(cachedPrice.size()))
    }

    @Test
    fun `two caches on one store share its values`() {
        val store = InMemoryCacheStore<String, String>(10)
        val first = run(::price.cached(store))
        val second = run(::price.cachedWithTTL(store, 5.minutes))

        assertEquals(listOf("kettle#1", "kettle#1"), listOf(run(first("kettle")), run(second("kettle"))))
        assertEquals(CacheLookup.Hit("kettle#1"), run(store.get("kettle")))
    }

    @Test
    fun `a failure is kept by the cache and never written to its store`() {
        val store = InMemoryCacheStore<String, String>(10)
        val first = run(::price.cached(store))
        val second = run(::price.cached(store))
        failing = setOf("kettle")

        val failed = listOf(attempt(first("kettle")), attempt(first("kettle")))
        failing = emptySet()
        val other = attempt(second("kettle"))

        assertEquals(listOf<Result<String, NoPrice>>(Failure(NoPrice("kettle")), Failure(NoPrice("kettle"))), failed)
        assertEquals(Success("kettle#2"), other)
        assertEquals(CacheLookup.Hit("kettle#2"), run(store.get("kettle")))
    }

    @Test
    fun `a store that is down is reported and the function still answers`() {
        val cachedPrice = run(::price.cached(BrokenStore()))

        val values = listOf(run(cachedPrice("kettle")), run(cachedPrice("kettle")))

        assertEquals(listOf("kettle#1", "kettle#2"), values)
        assertEquals(4, reported.size)
        assertEquals(setOf("the store is down"), reported.flatMap { it.defects }.map { it.message }.toSet())
        assertEquals(Unit, run(cachedPrice.invalidateAll()))
    }

    @Test
    fun `making a cache with no room is a defect`() {
        val exit = runtime.runExit(::price.cached(capacity = 0))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasDies())
    }
}
