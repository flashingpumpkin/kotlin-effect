package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A first-in first-out queue shared between fibers. Backed by a fair [ArrayBlockingQueue] when it has a capacity and
 * by a [LinkedBlockingQueue] when it is unbounded. After [shutdown] every operation ends in interruption.
 */
public class Queue<A> private constructor(private val strategy: Strategy, private val items: BlockingQueue<Any>) {
    private enum class Strategy { BackPressure, Dropping, Sliding }

    private object NullItem

    /** The reason [poll] gives when the queue holds no item. */
    public data object Empty

    private val open = AtomicBoolean(true)
    private val waiting = ConcurrentHashMap<Any, FiberRuntime>()

    /** Adds [item]. Returns false when a dropping queue is full. */
    public fun offer(item: A): Effect<Boolean, Nothing> = offerAll(listOf(item))

    /**
     * Adds every item in order. A bounded queue waits until all of them are in; if it is interrupted, the items
     * offered before the interruption stay in the queue. A dropping queue drops each item that does not fit and
     * returns false if it dropped any. A sliding queue always returns true; see [sliding].
     */
    public fun offerAll(items: Iterable<A>): Effect<Boolean, Nothing> = Defer {
        val batch = items.map(::encode)
        when (strategy) {
            Strategy.BackPressure -> waitFor {
                batch.forEach(this.items::put)
                true
            }
            Strategy.Dropping -> whileOpen { batch.count { !this.items.offer(it) } == 0 }
            Strategy.Sliding -> whileOpen {
                batch.forEach { item -> while (!this.items.offer(item)) this.items.poll() }
                true
            }
        }
    }

    /** Takes the oldest item, waiting while the queue is empty. */
    public fun take(): Effect<A, Nothing> = waitFor { decode(items.take()) }

    /** Takes every item in the queue without waiting. */
    public fun takeAll(): Effect<List<A>, Nothing> = takeUpTo(Int.MAX_VALUE)

    /** Takes up to [max] items without waiting. */
    public fun takeUpTo(max: Int): Effect<List<A>, Nothing> = whileOpen {
        val taken = ArrayList<Any>()
        items.drainTo(taken, max.coerceAtLeast(0))
        taken.map(::decode)
    }

    /** Takes the oldest item, or returns [Empty] without waiting. */
    public fun poll(): Effect<Result<A, Empty>, Nothing> = whileOpen {
        listOfNotNull(items.poll()).map<Any, Result<A, Empty>> { Success(decode(it)) }.ifEmpty { listOf(Failure(Empty)) }.first()
    }

    /** Succeeds with the number of items in the queue. After [shutdown] it ends in interruption. */
    public fun size(): Effect<Int, Nothing> = whileOpen { items.size }

    /** Shuts the queue down, drops its items and interrupts the wait of every fiber waiting on it. */
    public fun shutdown(): Effect<Unit, Nothing> = Sync {
        if (open.compareAndSet(true, false)) {
            waiting.forEach { (region, fiber) ->
                fiber.interruptRegion(region)
                fiber.wakeBlockedOn(region)
            }
        }
    }

    /** Succeeds with true once [shutdown] has run. */
    public fun isShutdown(): Effect<Boolean, Nothing> = Sync { !open.get() }

    private fun <T> whileOpen(body: () -> T): Effect<T, Nothing> = Defer { if (open.get()) Sync(body) else Effect.interrupt }

    private fun <T> waitFor(block: () -> T): Effect<T, Nothing> = WithFiber { fiber ->
        val region = Any()
        Region(
            region,
            Blocking(region) {
                waiting[region] = fiber
                try {
                    if (!open.get()) abandon(fiber, region)
                    block().also { if (!open.get()) abandon(fiber, region) }
                } finally {
                    waiting.remove(region)
                }
            },
        ) { Effect.interrupt }
    }

    private fun abandon(fiber: FiberRuntime, region: Any): Nothing {
        fiber.interruptRegion(region)
        throw InterruptedException("The queue was shut down")
    }

    private fun encode(item: A): Any = item ?: NullItem

    @Suppress("UNCHECKED_CAST")
    private fun decode(item: Any): A = (if (item === NullItem) null else item) as A

    /** Creates queues. A capacity below one is a defect. */
    public companion object {
        /** A queue that makes offers wait while it holds [capacity] items. */
        public fun <A> bounded(capacity: Int): Effect<Queue<A>, Nothing> = make(Strategy.BackPressure, capacity)

        /** A queue that drops new items while it holds [capacity] items. */
        public fun <A> dropping(capacity: Int): Effect<Queue<A>, Nothing> = make(Strategy.Dropping, capacity)

        /**
         * A queue that drops its oldest item to make room for a new one. An offer always inserts its item and returns
         * true, and the queue never holds more than [capacity] items. A full queue removes its head and tries again
         * until the item fits, so under concurrent offers and takes it can drop an item that a concurrent take would
         * have made room for, and items offered concurrently enter in the order their insertions succeed.
         */
        public fun <A> sliding(capacity: Int): Effect<Queue<A>, Nothing> = make(Strategy.Sliding, capacity)

        /** A queue without a capacity limit. */
        public fun <A> unbounded(): Effect<Queue<A>, Nothing> = Sync { Queue(Strategy.Dropping, LinkedBlockingQueue()) }

        private fun <A> make(strategy: Strategy, capacity: Int): Effect<Queue<A>, Nothing> =
            checkedCount("Queue capacity", capacity, 1) { Sync { Queue(strategy, ArrayBlockingQueue(capacity, true)) } }
    }
}
