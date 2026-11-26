@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * A cache of the outcomes that a lookup produces, by input. It is itself a function from an input to an effect, so
 * it stands in for the function it caches.
 *
 * Making a cache is an effect, and a cache is shared by exactly the code that holds the one that was made. Make it
 * inside a run and it lasts for that run. Make it inside an [Effect.Companion.scoped] block and two blocks never share
 * a value. Make it once, where the application is wired, and every run shares it.
 *
 * Fibers that ask for one input at the same time share one lookup. An outcome is kept for its time to live, which may
 * depend on the outcome, and is then looked up again. A failed lookup is kept as well, so the lookup is not repeated
 * for a failure that has just happened: give failures a short time to live to try again soon. An interrupted lookup
 * is not kept. When the cache is full it drops the outcome that was used longest ago.
 *
 * ```kotlin
 * fun price(sku: Sku): Effect<Price, CatalogueError> = catalogue.price(sku)
 *
 * val total: Effect<Price, CatalogueError> = effect {
 *     val cachedPrice = ::price.cached(capacity = 500).bind()
 *     cachedPrice(Sku("kettle")).bind() + cachedPrice(Sku("kettle")).bind()
 * }
 * ```
 */
public class Cache<K : Any, V, E> internal constructor(
    private val entries: CacheStore<Any, Exit<V, E>>,
    private val timeToLive: (Exit<V, E>) -> Duration,
    private val keyOf: (K) -> Any,
    private val lookup: (K) -> Effect<V, E>,
) : (K) -> Effect<V, E> {
    private val flights = ConcurrentHashMap<Any, CachedEffect<V, E>>()

    /** The outcome for [input], from the cache or from one shared lookup. The same as [get]. */
    override fun invoke(input: K): Effect<V, E> = get(input)

    /** The outcome for [input], from the cache or from one shared lookup. */
    public fun get(input: K): Effect<V, E> = Effect.defer {
        val key = keyOf(input)
        flights.computeIfAbsent(key) { flight(input, key) }.get
    }

    /**
     * Looks [input] up again, whatever the cache holds for it, and keeps the new value when the lookup succeeds.
     * Until then, and when it fails, [get] keeps returning what it had.
     */
    public fun refresh(input: K): Effect<V, E> = Effect.defer { lookup(input) }.tap { value -> remember(keyOf(input), Exit.Success(value)) }

    /** Keeps [value] for [input], as if it had just been looked up. */
    public fun set(input: K, value: V): Effect<Unit, Nothing> = remember(keyOf(input), Exit.Success(value))

    /** Forgets [input], so the next call looks it up. */
    public fun invalidate(input: K): Effect<Unit, Nothing> = tolerating(Unit) { entries.remove(keyOf(input)) }

    /** Forgets every input. */
    public fun invalidateAll(): Effect<Unit, Nothing> = tolerating(Unit) { entries.clear() }

    /** Whether the cache holds an outcome for [input] that has not outlived its time. */
    public fun contains(input: K): Effect<Boolean, Nothing> = held(keyOf(input)).map { it is CacheLookup.Hit }

    /** The number of outcomes held. */
    public fun size(): Effect<Int, Nothing> = entries.size()

    private fun flight(input: K, key: Any): CachedEffect<V, E> {
        val self = AtomicReference<CachedEffect<V, E>>()
        val landing = Effect.sync { flights.remove(key, self.get()) }
        return CachedEffect(remembered(input, key).ensuring(landing), Duration.INFINITE).also(self::set)
    }

    private fun remembered(input: K, key: Any): Effect<V, E> = held(key).flatMap { found ->
        when (found) {
            is CacheLookup.Hit -> Effect.done(found.value)
            CacheLookup.Miss -> Effect.defer { lookup(input) }.exit().flatMap { exit -> remember(key, exit).andThen(Effect.done(exit)) }
        }
    }

    private fun held(key: Any): Effect<CacheLookup<Exit<V, E>>, Nothing> = tolerating<CacheLookup<Exit<V, E>>>(CacheLookup.Miss) { entries.get(key) }

    private fun remember(key: Any, exit: Exit<V, E>): Effect<Unit, Nothing> =
        if (exit is Exit.Failure && exit.cause.hasInterrupts()) Effect.unit
        else tolerating(Unit) { entries.put(key, exit, timeToLive(exit)) }

    private fun <A> tolerating(otherwise: A, storage: () -> Effect<A, Nothing>): Effect<A, Nothing> =
        Effect.defer(storage).reported().catchDefect { Effect.success(otherwise) }

    /** Makes caches. */
    public companion object {
        /**
         * Makes a cache in memory that holds at most [capacity] outcomes and keeps each for the time [timeToLive]
         * gives for it. A capacity below one is a defect.
         */
        public fun <K : Any, V, E> make(capacity: Int, timeToLive: (Exit<V, E>) -> Duration, lookup: (K) -> Effect<V, E>): Effect<Cache<K, V, E>, Nothing> =
            keyed(capacity, timeToLive, { it }, lookup)

        /**
         * Makes a cache that keeps its values in [store], so that every cache on that store shares them. Failed
         * lookups are kept in the memory of this cache, the last thousand of them, because a store holds values
         * only.
         */
        public fun <K : Any, V, E> make(store: CacheStore<K, V>, timeToLive: (Exit<V, E>) -> Duration, lookup: (K) -> Effect<V, E>): Effect<Cache<K, V, E>, Nothing> =
            Effect.sync { Cache(SplitEntries(store as CacheStore<Any, V>, InMemoryCacheStore(REMEMBERED_FAILURES)), timeToLive, { it }, lookup) }

        internal fun <K : Any, V, E> keyed(capacity: Int, timeToLive: (Exit<V, E>) -> Duration, key: (K) -> Any, lookup: (K) -> Effect<V, E>): Effect<Cache<K, V, E>, Nothing> =
            Effect.sync { Cache(InMemoryCacheStore(capacity), timeToLive, key, lookup) }

        private const val REMEMBERED_FAILURES = 1_000
    }
}

private class SplitEntries<V, E>(
    private val values: CacheStore<Any, V>,
    private val failures: CacheStore<Any, Exit.Failure<E>>,
) : CacheStore<Any, Exit<V, E>> {
    override fun get(key: Any): Effect<CacheLookup<Exit<V, E>>, Nothing> = failures.get(key).flatMap { failed ->
        when (failed) {
            is CacheLookup.Hit -> Effect.success(CacheLookup.Hit(failed.value))
            CacheLookup.Miss -> values.get(key).map { found ->
                when (found) {
                    is CacheLookup.Hit -> CacheLookup.Hit(Exit.Success(found.value))
                    CacheLookup.Miss -> CacheLookup.Miss
                }
            }
        }
    }

    override fun put(key: Any, value: Exit<V, E>, timeToLive: Duration): Effect<Unit, Nothing> = when (value) {
        is Exit.Success -> values.put(key, value.value, timeToLive).andThen(failures.remove(key))
        is Exit.Failure -> failures.put(key, value, timeToLive)
    }

    override fun remove(key: Any): Effect<Unit, Nothing> = values.remove(key).andThen(failures.remove(key))

    override fun clear(): Effect<Unit, Nothing> = values.clear().andThen(failures.clear())

    override fun size(): Effect<Int, Nothing> = values.size().flatMap { held -> failures.size().map { held + it } }
}
