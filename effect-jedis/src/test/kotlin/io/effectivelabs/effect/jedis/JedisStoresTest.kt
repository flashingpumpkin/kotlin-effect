package io.effectivelabs.effect.jedis

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.cached
import io.effectivelabs.effect.cachedWithTTL
import io.effectivelabs.effect.durable.DurableQueue
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.test.CacheStoreContract
import io.effectivelabs.effect.test.QueueStoreContract
import io.effectivelabs.effect.test.TestRuntime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class JedisStoresTest {
    private val server = RedisServer.start()
    private val stores = JedisStores(server.client())

    private fun cacheStore(name: String = UUID.randomUUID().toString()) = stores.cache<String, String>(name, encodeValue = { it }, decodeValue = { it })

    @AfterTest
    fun stop() {
        server.close()
    }

    @Test
    fun `the cache store keeps the contract`() {
        EffectRuntime.create().use { runtime ->
            CacheStoreContract.verify(runtime, pass = { LockSupport.parkNanos(it.inWholeNanoseconds) }) { cacheStore() }
        }
    }

    @Test
    fun `the queue store keeps the contract`() {
        EffectRuntime.create().use { runtime -> QueueStoreContract.verify(runtime) { stores.queue(UUID.randomUUID().toString()) } }
    }

    @Test
    fun `two cache stores with different names do not see each other, and clear leaves the other alone`() {
        val runtime = EffectRuntime.create()
        val rates = cacheStore("rates")
        val prices = cacheStore("prices")
        runtime.runSync(rates.put("USD", "1.25", Duration.INFINITE))
        runtime.runSync(prices.put("USD", "999", Duration.INFINITE))

        runtime.runSync(rates.clear())

        assertEquals(Success(0), runtime.runSync(rates.size()))
        assertEquals(Success(1), runtime.runSync(prices.size()))
    }

    @Test
    fun `a function cached on the server is looked up once by two caches that stand for two processes`() {
        val runtime = EffectRuntime.create()
        val lookups = AtomicInteger()
        val rate = { currency: String -> Effect.sync { "$currency#${lookups.incrementAndGet()}" } }
        val here = (runtime.runSync(rate.cached(cacheStore("shared"))) as Success).value
        val there = (runtime.runSync(rate.cachedWithTTL(cacheStore("shared"), 5.minutes)) as Success).value

        val values = listOf(runtime.runSync(here("USD")), runtime.runSync(there("USD")), runtime.runSync(here("USD")))

        assertEquals(List(3) { Success("USD#1") }, values)
        assertEquals(1, lookups.get())
    }

    @Test
    fun `a durable queue delivers through the server and ends empty`() {
        val runtime = TestRuntime.create()
        val queue = DurableQueue("emails", stores.queue("app"), encode = { it: String -> it }, decode = { it })
        val delivered = CopyOnWriteArrayList<String>()
        listOf("first", "second", "third").forEach { runtime.runSync(queue.offer(it)) }

        val claimed = runtime.runSync(queue.process { email -> Effect.sync { delivered += email } })

        assertEquals(Success(3), claimed)
        assertEquals(listOf("first", "second", "third"), delivered)
        assertEquals(Success(0), runtime.runSync(queue.size()))
    }

    @Test
    fun `more fibers than the client has connections all get through`() {
        val runtime = EffectRuntime.create()
        val store = JedisStores(server.client(), connections = 2).cache<String, String>("crowded", encodeValue = { it }, decodeValue = { it })

        val written = runtime.runSync(Effect.forEach((1..64).toList(), Concurrency.Unbounded) { store.put("key $it", "value $it", Duration.INFINITE) })

        assertEquals(64, (written as Success).value.size)
        assertEquals(Success(64), runtime.runSync(store.size()))
    }

    @Test
    fun `eight workers on one queue deliver every message once`() {
        val runtime = EffectRuntime.create()
        val store = stores.queue("busy")
        val queue = DurableQueue("jobs", store, encode = { it: String -> it }, decode = { it })
        val delivered = CopyOnWriteArrayList<String>()
        (1..200).forEach { runtime.runSync(queue.offer("job $it", id = "j$it")) }
        fun drain(): Effect<Unit, Nothing> =
            queue.process { job -> Effect.sync { delivered += job } }.flatMap { claimed -> if (claimed == 0) Effect.unit else drain() }

        runtime.runSync(Effect.forEach((1..8).toList(), Concurrency.Unbounded) { drain() })

        assertEquals(200, delivered.size)
        assertEquals(200, delivered.toSet().size)
        assertEquals(Success(0), runtime.runSync(queue.size()))
    }
}
