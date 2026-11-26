package docs

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.CacheLookup
import io.effectivelabs.effect.CacheStore
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.cachedWithTTL
import io.effectivelabs.effect.durable.DurableQueue
import io.effectivelabs.effect.durable.QueueStore
import io.effectivelabs.effect.jedis.JedisStores
import io.effectivelabs.effect.jedis.RedisServer
import io.effectivelabs.effect.test.CacheStoreContract
import io.effectivelabs.effect.test.QueueStoreContract
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectSuccess
import redis.clients.jedis.UnifiedJedis
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class JedisDocs {
    private val server = RedisServer.start()
    private val jedis: UnifiedJedis = server.client()
    private val runtime = TestRuntime.create()

    @AfterTest
    fun stop() {
        server.close()
    }

    @Test
    fun `the stores are built on one client`() {
        val stores = JedisStores(jedis, connections = 8)

        val rates: CacheStore<String, String> = stores.cache("rates", encodeValue = { it }, decodeValue = { it })
        val queues: QueueStore = stores.queue("app")

        assertEquals(Success(0), runtime.runSync(rates.size()))
        assertEquals(Success(0), runtime.runSync(queues.size("emails")))
    }

    @Test
    fun `a cache on the server is shared by the processes that name it`() {
        val lookups = AtomicInteger()
        val rate = { currency: String -> Effect.sync { "$currency rate #${lookups.incrementAndGet()}" } }
        val thisProcess = JedisStores(jedis).cache<String, String>("rates", encodeValue = { it }, decodeValue = { it })
        val anotherProcess = JedisStores(server.client()).cache<String, String>("rates", encodeValue = { it }, decodeValue = { it })
        val here = expectSuccess(runtime.runSync(rate.cachedWithTTL(thisProcess, timeToLive = 5.minutes)))
        val there = expectSuccess(runtime.runSync(rate.cachedWithTTL(anotherProcess, timeToLive = 5.minutes)))

        val first = runtime.runSync(here("USD"))
        val second = runtime.runSync(there("USD"))

        assertEquals(listOf(Success("USD rate #1"), Success("USD rate #1")), listOf(first, second))
        assertEquals(Success(CacheLookup.Hit("USD rate #1")), runtime.runSync(anotherProcess.get("USD")))
    }

    @Test
    fun `a value is turned into text and back`() {
        data class Rate(val currency: String, val pence: Int)
        val rates: CacheStore<String, Rate> = JedisStores(jedis).cache(
            name = "typed-rates",
            encodeValue = { rate -> "${rate.currency}:${rate.pence}" },
            decodeValue = { text -> Rate(text.substringBefore(":"), text.substringAfter(":").toInt()) },
        )

        runtime.runSync(rates.put("USD", Rate("USD", 79), timeToLive = 5.minutes))

        assertEquals(Success(CacheLookup.Hit(Rate("USD", 79))), runtime.runSync(rates.get("USD")))
        assertEquals("USD:79", jedis.get("typed-rates:USD"))
    }

    @Test
    fun `a durable queue keeps its messages on the server`() {
        val emails = DurableQueue("emails", JedisStores(jedis).queue("app"), encode = { it: String -> it }, decode = { it })
        val sent = CopyOnWriteArrayList<String>()
        runtime.runSync(emails.offer("welcome ada", id = "welcome-ada"))
        runtime.runSync(emails.offer("welcome ada", id = "welcome-ada"))
        runtime.runSync(emails.offer("welcome bob", id = "welcome-bob"))

        val delivered = runtime.runSync(emails.process { email -> Effect.sync { sent += email } })

        assertEquals(Success(2), delivered)
        assertEquals(listOf("welcome ada", "welcome bob"), sent)
    }

    @Test
    fun `the contracts check the stores against a server`() {
        val stores = JedisStores(jedis)

        CacheStoreContract.verify(runtime, pass = { LockSupport.parkNanos(it.inWholeNanoseconds) }) {
            stores.cache(UUID.randomUUID().toString(), encodeValue = { it }, decodeValue = { it })
        }
        QueueStoreContract.verify(runtime) { stores.queue(UUID.randomUUID().toString()) }
    }
}
