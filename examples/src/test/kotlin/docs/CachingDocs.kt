package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Cache
import io.effectivelabs.effect.Cache2
import io.effectivelabs.effect.Cache3
import io.effectivelabs.effect.CacheLookup
import io.effectivelabs.effect.CacheStore
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.InMemoryCacheStore
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.cached
import io.effectivelabs.effect.cachedInvalidateWithTTL
import io.effectivelabs.effect.cachedWithTTL
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.scoped
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectSuccess
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CachingDocs {
    data class NoRate(val currency: String)

    class RateProvider {
        val lookups = ConcurrentHashMap<String, Int>()
        var down = false

        fun rate(currency: String): Effect<String, NoRate> = Effect.defer {
            val count = lookups.merge(currency, 1, Int::plus)
            if (down) Effect.fail(NoRate(currency)) else Effect.success("$currency rate #$count")
        }

        fun cross(from: String, to: String): Effect<String, NoRate> = rate("$from/$to")

        fun crossOn(from: String, to: String, day: String): Effect<String, NoRate> = rate("$from/$to on $day")
    }

    private val runtime = TestRuntime.create()

    @Test
    fun `cached runs the effect once`() {
        val loads = AtomicInteger()
        val loadCatalogue: Effect<String, Nothing> = Effect.sync { "catalogue v${loads.incrementAndGet()}" }

        val catalogue: Effect<String, Nothing> = expectSuccess(runtime.runSync(loadCatalogue.cached()))

        assertEquals(Success("catalogue v1"), runtime.runSync(catalogue))
        assertEquals(Success("catalogue v1"), runtime.runSync(catalogue))
        assertEquals(1, loads.get())
    }

    @Test
    fun `cachedWithTTL runs the effect again once the outcome is old`() {
        val loads = AtomicInteger()
        val loadCatalogue: Effect<String, Nothing> = Effect.sync { "catalogue v${loads.incrementAndGet()}" }
        val catalogue = expectSuccess(runtime.runSync(loadCatalogue.cachedWithTTL(10.minutes)))

        val first = runtime.runSync(catalogue)
        runtime.clock.adjust(9.minutes)
        val stillFresh = runtime.runSync(catalogue)
        runtime.clock.adjust(1.minutes)
        val reloaded = runtime.runSync(catalogue)

        assertEquals(Success("catalogue v1"), first)
        assertEquals(Success("catalogue v1"), stillFresh)
        assertEquals(Success("catalogue v2"), reloaded)
    }

    @Test
    fun `cachedInvalidateWithTTL also returns an effect that drops the outcome`() {
        val loads = AtomicInteger()
        val loadCatalogue: Effect<String, Nothing> = Effect.sync { "catalogue v${loads.incrementAndGet()}" }
        val (catalogue, invalidate) = expectSuccess(runtime.runSync(loadCatalogue.cachedInvalidateWithTTL(10.minutes)))

        val first = runtime.runSync(catalogue)
        runtime.runSync(invalidate)
        val afterInvalidate = runtime.runSync(catalogue)

        assertEquals(Success("catalogue v1"), first)
        assertEquals(Success("catalogue v2"), afterInvalidate)
    }

    @Test
    fun `a function with a cache in front is called as before`() {
        val provider = RateProvider()

        val program: Effect<List<String>, NoRate> = effect {
            val cachedRate = provider::rate.cached(capacity = 100).bind()
            listOf(cachedRate("USD").bind(), cachedRate("USD").bind(), cachedRate("EUR").bind())
        }

        assertEquals(Success(listOf("USD rate #1", "USD rate #1", "EUR rate #1")), runtime.runSync(program))
        assertEquals(mapOf("USD" to 1, "EUR" to 1), provider.lookups.toMap())
    }

    @Test
    fun `Effect cached puts a cache in front of a lambda`() {
        val provider = RateProvider()

        val program: Effect<List<String>, NoRate> = effect {
            val cachedRate = Effect.cached(capacity = 100, timeToLive = 5.minutes) { currency: String -> provider.rate(currency) }.bind()
            listOf(cachedRate("USD").bind(), cachedRate("USD").bind())
        }

        assertEquals(Success(listOf("USD rate #1", "USD rate #1")), runtime.runSync(program))
    }

    @Test
    fun `a cache goes wherever the function went`() {
        val provider = RateProvider()
        fun convert(rateOf: (String) -> Effect<String, NoRate>): Effect<List<String>, NoRate> = Effect.forEach(listOf("USD", "USD", "USD")) { rateOf(it) }

        val program: Effect<List<String>, NoRate> = effect {
            val cachedRate = provider::rate.cached(capacity = 100).bind()
            convert(cachedRate).bind()
        }

        assertEquals(Success(List(3) { "USD rate #1" }), runtime.runSync(program))
    }

    @Test
    fun `a cache made inside an effect lasts for one run of it`() {
        val provider = RateProvider()
        val request: Effect<List<String>, NoRate> = effect {
            val cachedRate = provider::rate.cached(capacity = 100).bind()
            listOf(cachedRate("GBP").bind(), cachedRate("GBP").bind())
        }

        val first = runtime.runSync(request)
        val second = runtime.runSync(request)

        assertEquals(Success(listOf("GBP rate #1", "GBP rate #1")), first)
        assertEquals(Success(listOf("GBP rate #2", "GBP rate #2")), second)
    }

    @Test
    fun `two scoped blocks that each make a cache share nothing`() {
        val provider = RateProvider()
        val block: Effect<List<String>, NoRate> = Effect.scoped {
            val cachedRate = provider::rate.cached(capacity = 100).bind()
            listOf(cachedRate("GBP").bind(), cachedRate("GBP").bind())
        }

        val both = runtime.runSync(effect { block.bind() + block.bind() })

        assertEquals(Success(listOf("GBP rate #1", "GBP rate #1", "GBP rate #2", "GBP rate #2")), both)
    }

    @Test
    fun `a cache made once is shared by every run`() {
        val provider = RateProvider()
        val cachedRate: Cache<String, String, NoRate> = expectSuccess(runtime.runSync(provider::rate.cached(capacity = 100)))

        val first = runtime.runSync(cachedRate("GBP"))
        val second = runtime.runSync(cachedRate("GBP"))

        assertEquals(listOf(Success("GBP rate #1"), Success("GBP rate #1")), listOf(first, second))
    }

    @Test
    fun `fibers that ask together share one lookup`() {
        val lookups = AtomicInteger()

        val program: Effect<List<String>, Nothing> = effect {
            val answer = Deferred.make<String, Nothing>().bind()
            val cachedRate = Effect.cached(capacity = 100) { currency: String ->
                Effect.sync { lookups.incrementAndGet() }.andThen(answer.await()).map { "$currency $it" }
            }.bind()
            val askers = Effect.forEach(1..10) { cachedRate("USD").fork() }.bind()
            answer.succeed("1.27").bind()
            Effect.forEach(askers) { it.join() }.bind()
        }

        assertEquals(Success(List(10) { "USD 1.27" }), runtime.runSync(program))
        assertEquals(1, lookups.get())
    }

    @Test
    fun `an outcome is looked up again after its time to live`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cachedWithTTL(capacity = 100, timeToLive = 5.minutes)))

        runtime.runSync(cachedRate("USD"))
        runtime.clock.adjust(5.minutes)

        assertEquals(Success("USD rate #2"), runtime.runSync(cachedRate("USD")))
    }

    @Test
    fun `a failed lookup is kept`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cached(capacity = 100)))
        provider.down = true

        val failed = runtime.runSync(cachedRate("USD"))
        provider.down = false
        val stillFailed = runtime.runSync(cachedRate("USD"))

        assertEquals(listOf(Failure(NoRate("USD")), Failure(NoRate("USD"))), listOf(failed, stillFailed))
        assertEquals(1, provider.lookups["USD"])
    }

    @Test
    fun `a failure can be kept for a shorter time than a success`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(
            runtime.runSync(provider::rate.cachedWithTTL(capacity = 100) { exit -> if (exit is Exit.Success) 5.minutes else 10.seconds }),
        )
        provider.down = true
        runtime.runSync(cachedRate("USD"))
        provider.down = false

        runtime.clock.adjust(10.seconds)
        val recovered = runtime.runSync(cachedRate("USD"))
        runtime.clock.adjust(1.minutes)
        val kept = runtime.runSync(cachedRate("USD"))

        assertEquals(listOf(Success("USD rate #2"), Success("USD rate #2")), listOf(recovered, kept))
    }

    @Test
    fun `the input used longest ago is dropped at capacity`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cached(capacity = 2)))
        runtime.runSync(cachedRate("USD"))
        runtime.runSync(cachedRate("EUR"))
        runtime.runSync(cachedRate("USD"))

        runtime.runSync(cachedRate("GBP"))

        assertEquals(Success("USD rate #1"), runtime.runSync(cachedRate("USD")))
        assertEquals(Success("EUR rate #2"), runtime.runSync(cachedRate("EUR")))
    }

    @Test
    fun `Cache make takes a time to live for each outcome`() {
        val provider = RateProvider()
        val rates: Cache<String, String, NoRate> = expectSuccess(
            runtime.runSync(Cache.make(capacity = 100, timeToLive = { exit -> if (exit is Exit.Success) 5.minutes else 10.seconds }, lookup = provider::rate)),
        )

        runtime.runSync(rates.get("USD"))
        runtime.runSync(rates.get("EUR"))

        assertEquals(Success("USD rate #1"), runtime.runSync(rates.get("USD")))
        assertEquals(Success(true), runtime.runSync(rates.contains("EUR")))
        assertEquals(Success(false), runtime.runSync(rates.contains("GBP")))
        assertEquals(Success(2), runtime.runSync(rates.size()))
    }

    @Test
    fun `refresh keeps the old value until the new one is there`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cached(capacity = 100)))
        runtime.runSync(cachedRate("USD"))

        val refreshed = runtime.runSync(cachedRate.refresh("USD"))
        provider.down = true
        val failedRefresh = runtime.runSync(cachedRate.refresh("USD"))

        assertEquals(Success("USD rate #2"), refreshed)
        assertEquals(Failure(NoRate("USD")), failedRefresh)
        assertEquals(Success("USD rate #2"), runtime.runSync(cachedRate("USD")))
    }

    @Test
    fun `set keeps a value without a lookup`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cached(capacity = 100)))

        runtime.runSync(cachedRate.set("USD", "1.31 from the trade just booked"))

        assertEquals(Success("1.31 from the trade just booked"), runtime.runSync(cachedRate("USD")))
        assertEquals(emptyMap(), provider.lookups.toMap())
    }

    @Test
    fun `invalidate and invalidateAll forget inputs`() {
        val provider = RateProvider()
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cached(capacity = 100)))
        runtime.runSync(cachedRate("USD"))
        runtime.runSync(cachedRate("EUR"))

        runtime.runSync(cachedRate.invalidate("USD"))
        val usd = runtime.runSync(cachedRate("USD"))
        val eur = runtime.runSync(cachedRate("EUR"))
        runtime.runSync(cachedRate.invalidateAll())

        assertEquals(Success("USD rate #2"), usd)
        assertEquals(Success("EUR rate #1"), eur)
        assertEquals(Success(0), runtime.runSync(cachedRate.size()))
    }

    @Test
    fun `a function of two inputs is cached by both`() {
        val provider = RateProvider()
        val cachedCross: Cache2<String, String, String, NoRate> = expectSuccess(runtime.runSync(provider::cross.cachedWithTTL(capacity = 100, timeToLive = 5.minutes)))

        val seen = listOf(runtime.runSync(cachedCross("GBP", "USD")), runtime.runSync(cachedCross("GBP", "USD")), runtime.runSync(cachedCross("GBP", "EUR")))
        runtime.runSync(cachedCross.invalidate("GBP", "USD"))

        assertEquals(listOf(Success("GBP/USD rate #1"), Success("GBP/USD rate #1"), Success("GBP/EUR rate #1")), seen)
        assertEquals(Success(false), runtime.runSync(cachedCross.contains("GBP", "USD")))
    }

    @Test
    fun `a key says which inputs share an outcome`() {
        val provider = RateProvider()
        val cachedCross = expectSuccess(
            runtime.runSync(
                Effect.cached(capacity = 100, key = { from: String, to: String -> setOf(from, to) }) { from: String, to: String -> provider.cross(from, to) },
            ),
        )

        val there = runtime.runSync(cachedCross("GBP", "USD"))
        val back = runtime.runSync(cachedCross("USD", "GBP"))

        assertEquals(listOf(Success("GBP/USD rate #1"), Success("GBP/USD rate #1")), listOf(there, back))
    }

    @Test
    fun `a function of three inputs is cached by all three`() {
        val provider = RateProvider()
        val cachedCross: Cache3<String, String, String, String, NoRate> = expectSuccess(runtime.runSync(provider::crossOn.cached(capacity = 100)))

        val monday = runtime.runSync(cachedCross("GBP", "USD", "Monday"))
        val again = runtime.runSync(cachedCross("GBP", "USD", "Monday"))
        val tuesday = runtime.runSync(cachedCross("GBP", "USD", "Tuesday"))

        assertEquals(listOf(Success("GBP/USD on Monday rate #1"), Success("GBP/USD on Monday rate #1")), listOf(monday, again))
        assertEquals(Success("GBP/USD on Tuesday rate #1"), tuesday)
    }

    @Test
    fun `a store holds the values of a cache`() {
        val provider = RateProvider()
        val store = InMemoryCacheStore<String, String>(capacity = 100)
        val cachedRate = expectSuccess(runtime.runSync(provider::rate.cachedWithTTL(store, timeToLive = 5.minutes)))

        runtime.runSync(cachedRate("USD"))
        val held = runtime.runSync(store.get("USD"))
        val absent = runtime.runSync(store.get("EUR"))

        assertEquals(Success(CacheLookup.Hit("USD rate #1")), held)
        assertEquals(Success(CacheLookup.Miss), absent)
    }

    @Test
    fun `two caches on one store share its values`() {
        val provider = RateProvider()
        val store = InMemoryCacheStore<String, String>(capacity = 100)
        val forCheckout = expectSuccess(runtime.runSync(provider::rate.cached(store)))
        val forReports = expectSuccess(runtime.runSync(provider::rate.cached(store)))

        runtime.runSync(forCheckout("USD"))
        runtime.runSync(forReports("USD"))

        assertEquals(1, provider.lookups["USD"])
    }

    @Test
    fun `a store is driven directly`() {
        val store: CacheStore<String, String> = InMemoryCacheStore(capacity = 100)

        runtime.runSync(store.put("USD", "1.25", timeToLive = 5.minutes))
        runtime.runSync(store.put("EUR", "1.10", timeToLive = 5.minutes))
        runtime.runSync(store.remove("EUR"))
        val afterRemove = runtime.runSync(store.size())
        runtime.runSync(store.clear())

        assertEquals(Success(1), afterRemove)
        assertEquals(Success(0), runtime.runSync(store.size()))
    }
}
