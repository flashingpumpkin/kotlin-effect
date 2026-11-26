package io.effectivelabs.effect

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * A gate that starts closed. Fibers wait on it until it opens. Backed by a [CountDownLatch] of one, replaced by a
 * fresh one when [close] is called on an open latch.
 */
public class Latch private constructor() {
    private val current = AtomicReference(CountDownLatch(1))

    /** Opens the latch and releases every waiter. */
    public fun open(): Effect<Unit, Nothing> = Sync { current.get().countDown() }

    /** Closes the latch so later calls to [await] wait again. */
    public fun close(): Effect<Unit, Nothing> =
        Sync { current.updateAndGet { latch -> if (latch.count == 0L) CountDownLatch(1) else latch } }.asUnit()

    /** Waits until the latch is open. */
    public fun await(): Effect<Unit, Nothing> = Blocking { current.get().await() }

    /** Waits until the latch is open, then runs [effect]. */
    public fun <A, E> whenOpen(effect: Effect<A, E>): Effect<A, E> = FlatMap<Unit, A, E>(await()) { effect }

    /** Creates latches. */
    public companion object {
        /** Creates a closed latch. */
        public fun make(): Effect<Latch, Nothing> = Sync { Latch() }
    }
}
