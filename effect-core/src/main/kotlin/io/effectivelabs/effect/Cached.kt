package io.effectivelabs.effect

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Allocates a cache. The inner effect runs this effect once and then returns its outcome to every caller. */
public fun <A, E> Effect<A, E>.cached(): Effect<Effect<A, E>, Nothing> = cachedWithTTL(Duration.INFINITE)

/** Like [cached], but runs this effect again once the outcome is older than [timeToLive]. */
public fun <A, E> Effect<A, E>.cachedWithTTL(timeToLive: Duration): Effect<Effect<A, E>, Nothing> =
    cachedInvalidateWithTTL(timeToLive).map { it.first }

/** Like [cachedWithTTL], and also returns an effect that drops the cached outcome. */
public fun <A, E> Effect<A, E>.cachedInvalidateWithTTL(
    timeToLive: Duration,
): Effect<Pair<Effect<A, E>, Effect<Unit, Nothing>>, Nothing> = Sync {
    val cache = CachedEffect(this, timeToLive)
    cache.get to cache.invalidate
}

private sealed interface Expiry {
    data object Never : Expiry

    class At(val instant: Instant) : Expiry

    fun passed(now: Instant): Boolean = this is At && !now.isBefore(instant)
}

private sealed interface Outcome<A, E> {
    class Computed<A, E>(val exit: Exit<A, E>) : Outcome<A, E>

    class Abandoned<A, E> : Outcome<A, E>
}

private sealed interface CacheState<A, E> {
    class Empty<A, E> : CacheState<A, E>

    class Computing<A, E>(val outcome: Deferred<Outcome<A, E>, Nothing>) : CacheState<A, E>

    class Done<A, E>(val exit: Exit<A, E>, val expiry: Expiry) : CacheState<A, E>
}

private sealed interface Step<A, E> {
    class Hit<A, E>(val exit: Exit<A, E>) : Step<A, E>

    class Follow<A, E>(val outcome: Deferred<Outcome<A, E>, Nothing>) : Step<A, E>

    class Lead<A, E> : Step<A, E>
}

internal class CachedEffect<A, E>(private val source: Effect<A, E>, private val timeToLive: Duration) {
    private val state = AtomicReference<CacheState<A, E>>(CacheState.Empty())

    val get: Effect<A, E> = Effect.uninterruptibleMask { restore -> attempt(restore) }

    val invalidate: Effect<Unit, Nothing> = Sync {
        state.updateAndGet { current -> if (current is CacheState.Done) CacheState.Empty() else current }
    }.asUnit()

    private fun attempt(restore: Restore): Effect<A, E> =
        FlatMap(Deferred.make<Outcome<A, E>, Nothing>()) { fresh ->
            FlatMap(Effect.now()) { now ->
                when (val step = decide(fresh, now)) {
                    is Step.Hit -> Effect.done(step.exit)
                    is Step.Follow -> FlatMap(restore(step.outcome.await())) { outcome ->
                        when (outcome) {
                            is Outcome.Computed -> Effect.done(outcome.exit)
                            is Outcome.Abandoned -> attempt(restore)
                        }
                    }
                    is Step.Lead -> lead(fresh, restore)
                }
            }
        }

    private tailrec fun decide(fresh: Deferred<Outcome<A, E>, Nothing>, now: Instant): Step<A, E> {
        val current = state.get()
        val step = when (current) {
            is CacheState.Done -> if (current.expiry.passed(now)) Step.Lead() else Step.Hit(current.exit)
            is CacheState.Computing -> Step.Follow(current.outcome)
            is CacheState.Empty -> Step.Lead()
        }
        return if (step !is Step.Lead || state.compareAndSet(current, CacheState.Computing(fresh))) step else decide(fresh, now)
    }

    private fun lead(fresh: Deferred<Outcome<A, E>, Nothing>, restore: Restore): Effect<A, E> =
        FlatMap(restore(source).exit()) { exit ->
            FlatMap(Effect.now()) { now ->
                val interrupted = exit is Exit.Failure && exit.cause.hasInterrupts()
                state.updateAndGet { current ->
                    when {
                        current !is CacheState.Computing || current.outcome !== fresh -> current
                        interrupted -> CacheState.Empty()
                        else -> CacheState.Done(exit, expiryFrom(now))
                    }
                }
                val outcome: Outcome<A, E> = if (interrupted) Outcome.Abandoned() else Outcome.Computed(exit)
                FlatMap(fresh.succeed(outcome)) { Effect.done(exit) }
            }
        }

    private fun expiryFrom(now: Instant): Expiry =
        if (timeToLive.isInfinite()) Expiry.Never else Expiry.At(now.plus(timeToLive.toJavaDuration()))
}
