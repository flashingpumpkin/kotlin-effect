package io.effectivelabs.effect.jedis

import io.effectivelabs.effect.CacheStore
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.durable.QueueStore
import redis.clients.jedis.UnifiedJedis
import java.util.concurrent.Semaphore

/**
 * The stores that keep their state on Valkey or Redis, through one Jedis client.
 *
 * At most [connections] calls reach the client at once, and the rest wait their turn here. Keep the number at or
 * below the size of the client's connection pool, which is eight unless the client was configured otherwise. The
 * limit is not a tuning aid. The pool inside Jedis spins on a thread while it opens connections for more callers than
 * it has room for, and on virtual threads that can stop the connections from ever opening.
 *
 * A call blocks the fiber's thread on the socket and does not respond to interruption, so set a socket timeout on
 * the client. Closing the client is the caller's business.
 *
 * ```kotlin
 * val stores = JedisStores(RedisClient.create("localhost", 6379))
 * val rates: CacheStore<String, String> = stores.cache("rates", encodeValue = { it }, decodeValue = { it })
 * val emails = DurableQueue("emails", stores.queue("app"), encode = { it: String -> it }, decode = { it })
 * ```
 */
public class JedisStores(jedis: UnifiedJedis, connections: Int = 8) {
    private val client = GatedClient(jedis, connections)

    /**
     * A [CacheStore] named [name]. Each value is one string key named `name:key`, written with the time to live as
     * its expiry, so the server drops it and the runtime's clock plays no part.
     *
     * Give every cache a name of its own. Two stores with one name, in one process or in several, share their
     * values. [encodeKey] must give different text for different keys. [encodeValue] and [decodeValue] turn a value
     * into text and back. `clear` and `size` walk the keys of the cache with `SCAN`, which costs time in proportion
     * to the number of keys on the server.
     */
    public fun <K : Any, V> cache(
        name: String,
        encodeValue: (V) -> String,
        decodeValue: (String) -> V,
        encodeKey: (K) -> String = { it.toString() },
    ): CacheStore<K, V> = JedisCacheStore(client, name, encodeValue, decodeValue, encodeKey)

    /**
     * A [QueueStore] whose keys start with [prefix]. Every operation is one server-side script, so it is atomic and
     * two workers cannot lease one message.
     *
     * The keys of a queue are named `prefix:{queue}:...`. The braces put them in one hash slot, so the store also
     * works on a cluster. Instants are kept to the millisecond and come from the caller, as the port says, so
     * workers should keep their clocks in step. Messages last as long as the server keeps them: turn persistence on
     * for a queue that must survive a restart of the server.
     */
    public fun queue(prefix: String): QueueStore = JedisQueueStore(client, prefix)
}

internal class GatedClient(private val jedis: UnifiedJedis, connections: Int) {
    private val permits = Semaphore(connections)

    init {
        require(connections >= 1) { "A client needs at least one connection, not $connections" }
    }

    fun <A> call(command: (UnifiedJedis) -> A): Effect<A, Nothing> = Effect.sync {
        permits.acquireUninterruptibly()
        try {
            command(jedis)
        } finally {
            permits.release()
        }
    }
}
