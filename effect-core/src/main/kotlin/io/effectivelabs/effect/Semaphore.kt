package io.effectivelabs.effect

/** Counts permits and grants them to waiting fibers in arrival order. Backed by a fair [java.util.concurrent.Semaphore]. */
public class Semaphore internal constructor(initial: Int) {
    private val permits = java.util.concurrent.Semaphore(initial, true)

    /** Waits until [permits] permits are free and takes them. Interruptible while it waits. */
    public fun take(permits: Int = 1): Effect<Unit, Nothing> =
        checkedCount("Semaphore.take", permits, 1) { Blocking { this.permits.acquire(permits) } }

    /** Returns [permits] permits and wakes the waiters they satisfy. */
    public fun release(permits: Int = 1): Effect<Unit, Nothing> =
        checkedCount("Semaphore.release", permits, 1) { Sync { this.permits.release(permits) } }

    /** Succeeds with the number of free permits. */
    public fun available(): Effect<Int, Nothing> = Sync { permits.availablePermits() }

    /** Runs [effect] holding [permits] permits and returns them however it ends. */
    public fun <A, E> withPermits(permits: Int, effect: Effect<A, E>): Effect<A, E> =
        checkedCount("Semaphore.withPermits", permits, 1) {
            Effect.uninterruptibleMask { restore ->
                FlatMap<Unit, A, E>(restore(take(permits))) {
                    FlatMap(restore(effect).exit()) { exit -> finishWith(exit, release(permits)) }
                }
            }
        }

    /**
     * Takes [permits] permits when that many are free and no fiber is waiting ahead, and succeeds with whether it
     * did. It never waits.
     */
    public fun tryTake(permits: Int = 1): Effect<Boolean, Nothing> =
        checkedCount("Semaphore.tryTake", permits, 1) { Sync { this.permits.tryAcquire(permits, 0, java.util.concurrent.TimeUnit.NANOSECONDS) } }

    /**
     * Runs [effect] holding [permits] permits when they are free at once, and returns them however it ends.
     * Otherwise it runs [orElse] and never waits.
     */
    public fun <A, E> withPermitsOrElse(permits: Int, effect: Effect<A, E>, orElse: Effect<A, E>): Effect<A, E> =
        Effect.uninterruptibleMask { restore ->
            FlatMap<Boolean, A, E>(tryTake(permits)) { taken ->
                if (taken) FlatMap(restore(effect).exit()) { exit -> finishWith(exit, release(permits)) } else restore(orElse)
            }
        }

    /** Like [withPermits] with one permit. */
    public fun <A, E> withPermit(effect: Effect<A, E>): Effect<A, E> = withPermits(1, effect)

    /** Creates semaphores. */
    public companion object {
        /** Creates a semaphore with [permits] free permits. A negative count is a defect. */
        public fun make(permits: Int): Effect<Semaphore, Nothing> =
            checkedCount("Semaphore.make", permits, 0) { Sync { Semaphore(permits) } }
    }
}

internal inline fun <A, E> checkedCount(name: String, count: Int, minimum: Int, build: () -> Effect<A, E>): Effect<A, E> =
    if (count >= minimum) build() else Effect.die(IllegalArgumentException("$name needs a count of at least $minimum, got $count"))
