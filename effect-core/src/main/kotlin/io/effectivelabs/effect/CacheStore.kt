package io.effectivelabs.effect

import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** What a [CacheStore] answers for a key. */
public sealed interface CacheLookup<out V> {
    /**
     * The store holds a value that has not outlived its time.
     *
     * @property value The value that was stored.
     */
    public data class Hit<out V>(val value: V) : CacheLookup<V>

    /** The store holds nothing for the key, or what it held has outlived its time. */
    public data object Miss : CacheLookup<Nothing>
}

/**
 * Where a [Cache] keeps its values. [InMemoryCacheStore] keeps them in the process. `effect-jedis` has an
 * implementation on Valkey or Redis. Implement it to put a cache on any other store.
 *
 * A store keeps a value for the time to live it was put with and then stops returning it. How it measures that time
 * is its own business: the in-memory store reads the runtime's [Clock], and a remote store uses the clock of its
 * server. A storage fault is a defect. A [Cache] reports such a defect and carries on as if the store had missed.
 * `effect-test` has `CacheStoreContract`, which checks an implementation against these rules.
 */
public interface CacheStore<K : Any, V> {
    /** The value stored for [key], or [CacheLookup.Miss]. */
    public fun get(key: K): Effect<CacheLookup<V>, Nothing>

    /** Stores [value] for [key] for [timeToLive], in place of whatever was stored. An infinite time never expires. */
    public fun put(key: K, value: V, timeToLive: Duration): Effect<Unit, Nothing>

    /** Forgets [key]. */
    public fun remove(key: K): Effect<Unit, Nothing>

    /** Forgets every key of this store. */
    public fun clear(): Effect<Unit, Nothing>

    /** The number of keys held. A store may count values that have outlived their time and were not asked for since. */
    public fun size(): Effect<Int, Nothing>
}

/**
 * A [CacheStore] that keeps its values in the process. It holds at most [capacity] keys and drops the key that was
 * used longest ago when it is full. Time to live is measured on the runtime's [Clock].
 */
public class InMemoryCacheStore<K : Any, V>(private val capacity: Int) : CacheStore<K, V> {
    private class Entry<V>(val value: V, val expiresAt: Instant)

    private val lock = ReentrantLock()
    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    init {
        require(capacity >= 1) { "A cache needs a capacity of at least one, not $capacity" }
    }

    override fun get(key: K): Effect<CacheLookup<V>, Nothing> = Effect.now().map { now ->
        lock.withLock {
            val entry = entries[key]
            when {
                entry == null -> CacheLookup.Miss
                !now.isBefore(entry.expiresAt) -> CacheLookup.Miss.also { entries.remove(key) }
                else -> CacheLookup.Hit(entry.value)
            }
        }
    }

    override fun put(key: K, value: V, timeToLive: Duration): Effect<Unit, Nothing> = Effect.now().map { now ->
        val expiresAt = if (timeToLive.isInfinite()) Instant.MAX else now.plus(timeToLive.toJavaDuration())
        lock.withLock {
            entries[key] = Entry(value, expiresAt)
            val eldest = entries.keys.iterator()
            while (entries.size > capacity && eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            }
        }
    }

    override fun remove(key: K): Effect<Unit, Nothing> = Effect.sync { lock.withLock { entries.remove(key) } }.asUnit()

    override fun clear(): Effect<Unit, Nothing> = Effect.sync { lock.withLock { entries.clear() } }

    override fun size(): Effect<Int, Nothing> = Effect.sync { lock.withLock { entries.size } }
}
