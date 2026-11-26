package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicReference

/**
 * An outcome that one fiber completes once and other fibers wait for. The first completion wins and later ones are
 * ignored.
 */
public class Deferred<A, E> private constructor() {
    private val outcome = OneShot<Effect<A, E>>()

    /** The reason [poll] gives while the deferred is not complete. */
    public data object Pending

    /**
     * Waits until the deferred is complete and then ends with its outcome. Interruption ends the wait, and the other
     * waiters still receive the outcome.
     */
    public fun await(): Effect<A, E> = outcome.await { it }

    /**
     * Runs [outcome] once and completes the deferred with how it ended. Every waiter then receives that same
     * outcome. Succeeds with true for the completion that wins and with false once the deferred is already complete.
     */
    public fun complete(outcome: Effect<A, E>): Effect<Boolean, Nothing> =
        outcome.exit().flatMap { exit -> Sync { this.outcome.complete(Effect.done(exit)) } }

    /** Completes the deferred with the success [value]. Succeeds with false when it was already complete. */
    public fun succeed(value: A): Effect<Boolean, Nothing> = done(Exit.Success(value))

    /** Completes the deferred with the typed error [error]. Succeeds with false when it was already complete. */
    public fun fail(error: E): Effect<Boolean, Nothing> = failCause(Cause.fail(error))

    /** Completes the deferred with the failure [cause]. Succeeds with false when it was already complete. */
    public fun failCause(cause: Cause<E>): Effect<Boolean, Nothing> = done(Exit.Failure(cause))

    /** Completes the deferred with the defect [defect]. Succeeds with false when it was already complete. */
    public fun die(defect: Throwable): Effect<Boolean, Nothing> = done(Exit.Failure(Cause.die(defect)))

    /** Completes the deferred with [exit]. Succeeds with false when it was already complete. */
    public fun done(exit: Exit<A, E>): Effect<Boolean, Nothing> = Sync { outcome.complete(Effect.done(exit)) }

    /**
     * Completes the deferred with an interruption by the calling fiber. Each waiter fails with that interruption,
     * which [catchCause] can recover. Succeeds with false when it was already complete.
     */
    public fun interrupt(): Effect<Boolean, Nothing> = WithFiber { fiber -> done(Exit.Failure(Cause.interrupt(fiber.id))) }

    /** Succeeds with true once the deferred is complete. */
    public fun isDone(): Effect<Boolean, Nothing> = Sync { outcome.isDone }

    /** Succeeds with the completed outcome as `Success`, or with a `Failure` of [Pending] without waiting. */
    public fun poll(): Effect<Result<Effect<A, E>, Pending>, Nothing> = Sync {
        outcome.peek().map<Effect<A, E>, Result<Effect<A, E>, Pending>> { Success(it) }.ifEmpty { listOf(Failure(Pending)) }.first()
    }

    /** Creates deferreds. */
    public companion object {
        /** Creates an incomplete deferred. */
        public fun <A, E> make(): Effect<Deferred<A, E>, Nothing> = Sync { Deferred() }
    }
}

/**
 * A mutable reference that fibers share. Each operation is atomic. Backed by an
 * [java.util.concurrent.atomic.AtomicReference]. An update function can run more than once under contention, so it
 * must not have side effects. Use [SynchronizedRef] for an effectful update.
 */
public class Ref<A> private constructor(initial: A) {
    private val value = AtomicReference(initial)

    /** Reads the current value. */
    public fun get(): Effect<A, Nothing> = Sync { value.get() }

    /** Replaces the value with [next]. */
    public fun set(next: A): Effect<Unit, Nothing> = Sync { value.set(next) }

    /** Replaces the value with [next] and succeeds with the old value. */
    public fun getAndSet(next: A): Effect<A, Nothing> = Sync { value.getAndSet(next) }

    /** Replaces the value with [f] of it. A throw inside [f] is a defect and leaves the value unchanged. */
    public fun update(f: (A) -> A): Effect<Unit, Nothing> = Sync { value.updateAndGet(f) }.asUnit()

    /** Replaces the value with [f] of it and succeeds with the new value. */
    public fun updateAndGet(f: (A) -> A): Effect<A, Nothing> = Sync { value.updateAndGet(f) }

    /** Replaces the value with [f] of it and succeeds with the old value. */
    public fun getAndUpdate(f: (A) -> A): Effect<A, Nothing> = Sync { value.getAndUpdate(f) }

    /**
     * Replaces the value with [f] of it when [condition] holds for it, and succeeds with whether it did. The check
     * and the change are one atomic step.
     */
    public fun updateIf(condition: (A) -> Boolean, f: (A) -> A): Effect<Boolean, Nothing> =
        modify { current -> if (condition(current)) true to f(current) else false to current }

    /** Computes a result and a new value from the current value with [f], stores the new value and succeeds with the result. */
    public fun <B> modify(f: (A) -> Pair<B, A>): Effect<B, Nothing> = Sync { modifyNow(f) }

    private tailrec fun <B> modifyNow(f: (A) -> Pair<B, A>): B {
        val current = value.get()
        val (result, next) = f(current)
        return if (value.compareAndSet(current, next)) result else modifyNow(f)
    }

    /** Creates references. */
    public companion object {
        /** Creates a reference that holds [initial]. Each run of this effect creates a fresh reference. */
        public fun <A> make(initial: A): Effect<Ref<A>, Nothing> = Sync { Ref(initial) }
    }
}
