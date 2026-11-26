@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import kotlin.time.Duration

/**
 * Makes a cache in front of [lookup], in memory, holding at most [capacity] outcomes and keeping each for
 * [timeToLive]. Bind it and call the result as the function it caches. See [Cache] for what is kept and who shares
 * it.
 *
 * ```kotlin
 * val cachedPrice = Effect.cached(capacity = 500) { sku: Sku -> catalogue.price(sku) }.bind()
 * ```
 */
public fun <A : Any, V, E> Effect.Companion.cached(capacity: Int, timeToLive: Duration = Duration.INFINITE, lookup: (A) -> Effect<V, E>): Effect<Cache<A, V, E>, Nothing> =
    Cache.make(capacity, { timeToLive }, lookup)

/**
 * Like the other [cached], with inputs that share a [key] sharing one outcome. Use it when only part of the input
 * says which outcome it is.
 */
public fun <A : Any, V, E> Effect.Companion.cached(capacity: Int, timeToLive: Duration = Duration.INFINITE, key: (A) -> Any, lookup: (A) -> Effect<V, E>): Effect<Cache<A, V, E>, Nothing> =
    Cache.keyed(capacity, { timeToLive }, key, lookup)

/** Makes a cache in front of this function, in memory, that holds at most [capacity] outcomes and never expires them. */
public fun <K : Any, V, E> ((K) -> Effect<V, E>).cached(capacity: Int): Effect<Cache<K, V, E>, Nothing> =
    Cache.make(capacity, { Duration.INFINITE }, this)

/** Makes a cache in front of this function, in memory, that keeps each outcome for [timeToLive]. */
public fun <K : Any, V, E> ((K) -> Effect<V, E>).cachedWithTTL(capacity: Int, timeToLive: Duration): Effect<Cache<K, V, E>, Nothing> =
    Cache.make(capacity, { timeToLive }, this)

/**
 * Makes a cache in front of this function, in memory, that keeps each outcome for the time [timeToLive] gives for
 * it. Use it to keep a failure for a shorter time than a success.
 */
public fun <K : Any, V, E> ((K) -> Effect<V, E>).cachedWithTTL(capacity: Int, timeToLive: (Exit<V, E>) -> Duration): Effect<Cache<K, V, E>, Nothing> =
    Cache.make(capacity, timeToLive, this)

/** Makes a cache in front of this function that keeps its values in [store] and never expires them. */
public fun <K : Any, V, E> ((K) -> Effect<V, E>).cached(store: CacheStore<K, V>): Effect<Cache<K, V, E>, Nothing> =
    Cache.make(store, { Duration.INFINITE }, this)

/** Makes a cache in front of this function that keeps its values in [store] for [timeToLive]. */
public fun <K : Any, V, E> ((K) -> Effect<V, E>).cachedWithTTL(store: CacheStore<K, V>, timeToLive: Duration): Effect<Cache<K, V, E>, Nothing> =
    Cache.make(store, { timeToLive }, this)

/**
 * A [Cache] in front of a function of two inputs. It is called as that function is, and its other methods take
 * the same inputs. The inputs together are the key, unless the cache was made with a key function.
 */
public class Cache2<A, B, V, E> internal constructor(private val cache: Cache<Pair<A, B>, V, E>) : (A, B) -> Effect<V, E> {
    /** The outcome for these inputs, from the cache or from one shared lookup. The same as [get]. */
    override fun invoke(a: A, b: B): Effect<V, E> = cache.get(Pair(a, b))

    /** The outcome for these inputs, from the cache or from one shared lookup. */
    public fun get(a: A, b: B): Effect<V, E> = cache.get(Pair(a, b))

    /** Looks these inputs up again and keeps the new value when the lookup succeeds. */
    public fun refresh(a: A, b: B): Effect<V, E> = cache.refresh(Pair(a, b))

    /** Keeps [value] for these inputs, as if it had just been looked up. */
    public fun set(a: A, b: B, value: V): Effect<Unit, Nothing> = cache.set(Pair(a, b), value)

    /** Forgets these inputs, so the next call looks them up. */
    public fun invalidate(a: A, b: B): Effect<Unit, Nothing> = cache.invalidate(Pair(a, b))

    /** Forgets every input. */
    public fun invalidateAll(): Effect<Unit, Nothing> = cache.invalidateAll()

    /** Whether the cache holds an outcome for these inputs that has not outlived its time. */
    public fun contains(a: A, b: B): Effect<Boolean, Nothing> = cache.contains(Pair(a, b))

    /** The number of outcomes held. */
    public fun size(): Effect<Int, Nothing> = cache.size()
}

/** Makes a cache in front of a [lookup] of two inputs. See the one-input [cached]. */
public fun <A, B, V, E> Effect.Companion.cached(capacity: Int, timeToLive: Duration = Duration.INFINITE, lookup: (A, B) -> Effect<V, E>): Effect<Cache2<A, B, V, E>, Nothing> =
    Cache.make<Pair<A, B>, V, E>(capacity, { timeToLive }) { lookup(it.first, it.second) }.map { Cache2(it) }

/** Makes a cache in front of a [lookup] of two inputs, in which inputs that share a [key] share one outcome. */
public fun <A, B, V, E> Effect.Companion.cached(capacity: Int, timeToLive: Duration = Duration.INFINITE, key: (A, B) -> Any, lookup: (A, B) -> Effect<V, E>): Effect<Cache2<A, B, V, E>, Nothing> =
    Cache.keyed<Pair<A, B>, V, E>(capacity, { timeToLive }, { key(it.first, it.second) }) { lookup(it.first, it.second) }.map { Cache2(it) }

/** Makes a cache in front of this function of two inputs, in memory, that never expires an outcome. */
public fun <A, B, V, E> ((A, B) -> Effect<V, E>).cached(capacity: Int): Effect<Cache2<A, B, V, E>, Nothing> =
    Effect.cached(capacity, Duration.INFINITE, this)

/** Makes a cache in front of this function of two inputs, in memory, that keeps each outcome for [timeToLive]. */
public fun <A, B, V, E> ((A, B) -> Effect<V, E>).cachedWithTTL(capacity: Int, timeToLive: Duration): Effect<Cache2<A, B, V, E>, Nothing> =
    Effect.cached(capacity, timeToLive, this)

/**
 * A [Cache] in front of a function of three inputs. It is called as that function is, and its other methods take
 * the same inputs. The inputs together are the key, unless the cache was made with a key function.
 */
public class Cache3<A, B, C, V, E> internal constructor(private val cache: Cache<Triple<A, B, C>, V, E>) : (A, B, C) -> Effect<V, E> {
    /** The outcome for these inputs, from the cache or from one shared lookup. The same as [get]. */
    override fun invoke(a: A, b: B, c: C): Effect<V, E> = cache.get(Triple(a, b, c))

    /** The outcome for these inputs, from the cache or from one shared lookup. */
    public fun get(a: A, b: B, c: C): Effect<V, E> = cache.get(Triple(a, b, c))

    /** Looks these inputs up again and keeps the new value when the lookup succeeds. */
    public fun refresh(a: A, b: B, c: C): Effect<V, E> = cache.refresh(Triple(a, b, c))

    /** Keeps [value] for these inputs, as if it had just been looked up. */
    public fun set(a: A, b: B, c: C, value: V): Effect<Unit, Nothing> = cache.set(Triple(a, b, c), value)

    /** Forgets these inputs, so the next call looks them up. */
    public fun invalidate(a: A, b: B, c: C): Effect<Unit, Nothing> = cache.invalidate(Triple(a, b, c))

    /** Forgets every input. */
    public fun invalidateAll(): Effect<Unit, Nothing> = cache.invalidateAll()

    /** Whether the cache holds an outcome for these inputs that has not outlived its time. */
    public fun contains(a: A, b: B, c: C): Effect<Boolean, Nothing> = cache.contains(Triple(a, b, c))

    /** The number of outcomes held. */
    public fun size(): Effect<Int, Nothing> = cache.size()
}

/** Makes a cache in front of a [lookup] of three inputs. See the one-input [cached]. */
public fun <A, B, C, V, E> Effect.Companion.cached(capacity: Int, timeToLive: Duration = Duration.INFINITE, lookup: (A, B, C) -> Effect<V, E>): Effect<Cache3<A, B, C, V, E>, Nothing> =
    Cache.make<Triple<A, B, C>, V, E>(capacity, { timeToLive }) { lookup(it.first, it.second, it.third) }.map { Cache3(it) }

/** Makes a cache in front of a [lookup] of three inputs, in which inputs that share a [key] share one outcome. */
public fun <A, B, C, V, E> Effect.Companion.cached(capacity: Int, timeToLive: Duration = Duration.INFINITE, key: (A, B, C) -> Any, lookup: (A, B, C) -> Effect<V, E>): Effect<Cache3<A, B, C, V, E>, Nothing> =
    Cache.keyed<Triple<A, B, C>, V, E>(capacity, { timeToLive }, { key(it.first, it.second, it.third) }) { lookup(it.first, it.second, it.third) }.map { Cache3(it) }

/** Makes a cache in front of this function of three inputs, in memory, that never expires an outcome. */
public fun <A, B, C, V, E> ((A, B, C) -> Effect<V, E>).cached(capacity: Int): Effect<Cache3<A, B, C, V, E>, Nothing> =
    Effect.cached(capacity, Duration.INFINITE, this)

/** Makes a cache in front of this function of three inputs, in memory, that keeps each outcome for [timeToLive]. */
public fun <A, B, C, V, E> ((A, B, C) -> Effect<V, E>).cachedWithTTL(capacity: Int, timeToLive: Duration): Effect<Cache3<A, B, C, V, E>, Nothing> =
    Effect.cached(capacity, timeToLive, this)
