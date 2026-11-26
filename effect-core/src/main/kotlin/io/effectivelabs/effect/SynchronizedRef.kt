package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicReference

/**
 * A mutable reference whose updates, including effectful ones, run one at a time in arrival order. Backed by an
 * [AtomicReference] guarded by a fair one-permit [Semaphore]. Updates are not reentrant.
 */
public class SynchronizedRef<A> private constructor(initial: A) {
    private val permit = Semaphore(1)
    private val current = AtomicReference(initial)

    /** Reads the current value without waiting for an update in progress. */
    public fun get(): Effect<A, Nothing> = Sync { current.get() }

    /** Replaces the value with [next] once earlier updates have finished. */
    public fun set(next: A): Effect<Unit, Nothing> = modify { Unit to next }

    /** Replaces the value with [next] and succeeds with the old value. */
    public fun getAndSet(next: A): Effect<A, Nothing> = modify { it to next }

    /** Replaces the value with [f] of it. */
    public fun update(f: (A) -> A): Effect<Unit, Nothing> = modify { Unit to f(it) }

    /** Replaces the value with [f] of it and succeeds with the new value. */
    public fun updateAndGet(f: (A) -> A): Effect<A, Nothing> = modify { f(it).let { next -> next to next } }

    /** Replaces the value with [f] of it and succeeds with the old value. */
    public fun getAndUpdate(f: (A) -> A): Effect<A, Nothing> = modify { it to f(it) }

    /** Computes a result and a new value with [f], stores the new value and succeeds with the result. */
    public fun <B> modify(f: (A) -> Pair<B, A>): Effect<B, Nothing> = modifyEffect { Sync { f(it) } }

    /**
     * Replaces the value with the outcome of the effect [f] builds from it. A failure, defect or interruption of that
     * effect leaves the value unchanged.
     */
    public fun <E> updateEffect(f: (A) -> Effect<A, E>): Effect<Unit, E> = modifyEffect { f(it).map { next -> Unit to next } }

    /** Like [updateEffect], and succeeds with the new value. */
    public fun <E> updateAndGetEffect(f: (A) -> Effect<A, E>): Effect<A, E> = modifyEffect { f(it).map { next -> next to next } }

    /** Like [updateEffect], and succeeds with the old value. */
    public fun <E> getAndUpdateEffect(f: (A) -> Effect<A, E>): Effect<A, E> = modifyEffect { previous -> f(previous).map { previous to it } }

    /** Runs [f] on the current value while holding the reference, stores the new value and returns the result. */
    public fun <B, E> modifyEffect(f: (A) -> Effect<Pair<B, A>, E>): Effect<B, E> = Effect.uninterruptibleMask { restore ->
        FlatMap<Unit, B, E>(restore(permit.take(1))) {
            FlatMap(restore(Defer { f(current.get()) }).exit()) { exit ->
                FlatMap(Sync { commit(exit) }) { result -> finishWith(result, permit.release(1)) }
            }
        }
    }

    private fun <B, E> commit(exit: Exit<Pair<B, A>, E>): Exit<B, E> = when (exit) {
        is Exit.Success -> {
            current.set(exit.value.second)
            Exit.Success(exit.value.first)
        }
        is Exit.Failure -> exit
    }

    /** Creates synchronized references. */
    public companion object {
        /** Creates a synchronized reference that holds [initial]. */
        public fun <A> make(initial: A): Effect<SynchronizedRef<A>, Nothing> = Sync { SynchronizedRef(initial) }
    }
}
