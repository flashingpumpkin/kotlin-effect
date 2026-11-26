package io.effectivelabs.effect

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.toKotlinDuration

/**
 * Where a [RateLimiter] keeps its buckets. [InMemoryRateLimitStore] keeps them in the process. Implement it on a
 * shared store to hold one limit across several processes.
 */
public interface RateLimitStore {
    /**
     * Takes one token from the bucket of [key], which holds at most [capacity] tokens and gains one every
     * [interval]. A bucket starts full. Succeeds with zero when a token was taken, and otherwise with the time until
     * the next token is there. The check and the take are one atomic step. Callers read the clock before they call,
     * so [now] can be earlier than the [now] of a call that came before. A bucket's time never moves back.
     */
    public fun take(key: String, now: Instant, capacity: Int, interval: Duration): Effect<Duration, Nothing>
}

/** A [RateLimitStore] that keeps its buckets in the process. */
public class InMemoryRateLimitStore : RateLimitStore {
    private class Bucket(val tokens: Double, val at: Instant)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    override fun take(key: String, now: Instant, capacity: Int, interval: Duration): Effect<Duration, Nothing> = Effect.sync {
        var wait = Duration.ZERO
        buckets.compute(key) { _, known ->
            val bucket = known ?: Bucket(capacity.toDouble(), now)
            val at = maxOf(bucket.at, now)
            val gained = java.time.Duration.between(bucket.at, at).toKotlinDuration() / interval
            val tokens = minOf(capacity.toDouble(), bucket.tokens + gained)
            if (tokens >= 1.0) Bucket(tokens - 1.0, at)
            else {
                wait = maxOf(1.nanoseconds, interval * (1.0 - tokens))
                Bucket(tokens, at)
            }
        }
        wait
    }
}

/**
 * Limits how often something runs, per key, with a token bucket: [limit] runs per [per], with bursts of up to
 * [burst]. Use one key for each thing that has a limit of its own, such as a provider, a tenant or an account.
 *
 * ```kotlin
 * val exchange = RateLimiter(limit = 10, per = 1.seconds)
 *
 * fun quote(symbol: Symbol): Effect<Quote, MarketError> = exchange.limit("quotes", client.quote(symbol))
 * ```
 */
public class RateLimiter(
    private val limit: Int,
    private val per: Duration,
    private val burst: Int = limit,
    private val store: RateLimitStore = InMemoryRateLimitStore(),
) {
    init {
        require(limit >= 1 && burst >= 1 && per > Duration.ZERO) { "A rate limiter needs a positive limit, burst and period" }
    }

    /** Runs [effect] once a token for [key] is free, waiting on the runtime's [Clock] for as long as that takes. */
    public fun <A, E> limit(key: String, effect: Effect<A, E>): Effect<A, E> =
        limitOrElse(key, effect) { wait -> Effect.sleep(wait).andThen(limit(key, effect)) }

    /** Runs [effect] when a token for [key] is free now, and otherwise [orElse] with the time until one is. */
    public fun <A, E> limitOrElse(key: String, effect: Effect<A, E>, orElse: (Duration) -> Effect<A, E>): Effect<A, E> =
        Effect.now().flatMap { now -> store.take(key, now, burst, per / limit) }.flatMap { wait -> if (wait == Duration.ZERO) effect else orElse(wait) }
}
