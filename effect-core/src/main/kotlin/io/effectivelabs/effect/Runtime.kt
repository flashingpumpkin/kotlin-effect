@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ThreadFactory
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/**
 * The runtime's source of time, a port of [EffectRuntime]. [Effect.sleep], [Effect.now], [timeout] and the schedules
 * read it. A test runtime supplies a clock with virtual time.
 */
public interface Clock {
    /** The current wall-clock instant. */
    public fun instant(): Instant

    /** A monotonic time in nanoseconds, for measuring elapsed time. */
    public fun nanoTime(): Long

    /** An effect that waits for [duration]. Interruption ends the wait. */
    public fun sleep(duration: Duration): Effect<Unit, Nothing>

    /** Supplies the system clock. */
    public companion object {
        /** The system clock. It sleeps with [Thread.sleep] and returns at once for a duration that is not positive. */
        public fun system(): Clock = SystemClock
    }
}

private object SystemClock : Clock {
    override fun instant(): Instant = Instant.now()

    override fun nanoTime(): Long = System.nanoTime()

    override fun sleep(duration: Duration): Effect<Unit, Nothing> =
        if (duration.isPositive()) Effect.sync { Thread.sleep(duration.toJavaDuration()) } else Effect.unit
}

/** The runtime's source of randomness, a port of [EffectRuntime]. [Effect.random] and [Schedule.jittered] draw from it. */
public interface Random {
    /** Draws an [Int]. */
    public fun nextInt(): Int

    /** Draws a [Long]. */
    public fun nextLong(): Long

    /** Draws a [Double] from 0.0 inclusive to 1.0 exclusive. */
    public fun nextDouble(): Double

    /** Draws a [Boolean]. */
    public fun nextBoolean(): Boolean

    /** Draws an [Int] from [minInclusive] inclusive to [maxExclusive] exclusive. */
    public fun nextBetween(minInclusive: Int, maxExclusive: Int): Int

    /** Supplies the standard sources of randomness. */
    public companion object {
        /** Draws from [java.util.concurrent.ThreadLocalRandom]. */
        public fun system(): Random = JavaRandom(java.util.concurrent.ThreadLocalRandom::current)

        /**
         * Draws from a [java.util.Random] built with [seed], so a runtime built with it gives the same draws every time
         * the program starts. The sequence carries on across runs on the same runtime.
         */
        public fun seeded(seed: Long): Random = java.util.Random(seed).let { seeded -> JavaRandom { seeded } }
    }
}

private class JavaRandom(private val source: () -> java.util.Random) : Random {
    override fun nextInt(): Int = source().nextInt()

    override fun nextLong(): Long = source().nextLong()

    override fun nextDouble(): Double = source().nextDouble()

    override fun nextBoolean(): Boolean = source().nextBoolean()

    override fun nextBetween(minInclusive: Int, maxExclusive: Int): Int = source().nextInt(minInclusive, maxExclusive)
}

/**
 * The concurrency backend, a port of [EffectRuntime]. It starts each forked fiber on a thread of its own. A fiber
 * holds its thread until it ends and blocks it while it waits. A bounded pool can therefore starve when fibers wait on
 * other fibers, so a backend should be unbounded. A backend that does not give each fiber a thread, such as an event
 * loop, cannot be plugged in.
 */
public fun interface FiberExecutor {
    /** Runs [fiber] on a thread that the fiber holds until it ends. */
    public fun start(fiber: Runnable)

    /** The supplied backends. */
    public companion object {
        /** Starts each fiber on a new virtual thread. This is the default. */
        public fun virtualThreads(): FiberExecutor = of(Thread.ofVirtual().name("effect-fiber-", 0).factory())

        /** Starts each fiber on a new daemon platform thread. */
        public fun platformThreads(): FiberExecutor = of(Thread.ofPlatform().name("effect-fiber-", 0).daemon(true).factory())

        /** Starts each fiber on a new thread from [threads]. */
        public fun of(threads: ThreadFactory): FiberExecutor = FiberExecutor { fiber -> threads.newThread(fiber).start() }

        /** Runs each fiber with [executor]. A bounded pool can starve, as [FiberExecutor] describes. */
        public fun of(executor: Executor): FiberExecutor = FiberExecutor { fiber -> executor.execute(fiber) }
    }
}

/**
 * How a fiber was started, as [FiberObserver] reports it. `RunSync` is a root fiber on the calling thread of
 * [EffectRuntime.runSync] or [EffectRuntime.runExit]. `RunFork` is a fiber started by [EffectRuntime.runFork].
 * `Fork` is a fiber forked by another fiber.
 */
public enum class FiberOrigin { RunSync, RunFork, Fork }

/**
 * Receives fiber lifecycle events, for the test runtime. A fiber counts as suspended only while it waits in a runtime
 * primitive or blocks in a `java.util.concurrent` primitive. A fiber blocked in user code inside `sync` counts as
 * running.
 */
@InternalEffectApi
public interface FiberObserver {
    /** Called when [fiber] starts. */
    public fun onStart(fiber: FiberId, origin: FiberOrigin)

    /** Called when [fiber] starts to wait. */
    public fun onSuspend(fiber: FiberId)

    /** Called when [fiber] stops waiting. */
    public fun onResume(fiber: FiberId)

    /** Called when [fiber] has ended, after its children have ended. */
    public fun onEnd(fiber: FiberId, origin: FiberOrigin)

    /** Called just before [fiber] blocks on [thread] in a `java.util.concurrent` primitive. Does nothing by default. */
    public fun onBlocked(fiber: FiberId, thread: Thread) {}

    /** Called just after [fiber] returns from a `java.util.concurrent` primitive. Does nothing by default. */
    public fun onUnblocked(fiber: FiberId) {}

    /** An observer that ignores every event. */
    public object None : FiberObserver {
        override fun onStart(fiber: FiberId, origin: FiberOrigin) {}

        override fun onSuspend(fiber: FiberId) {}

        override fun onResume(fiber: FiberId) {}

        override fun onEnd(fiber: FiberId, origin: FiberOrigin) {}
    }
}

/**
 * Runs effects at the edge of the program. Build one in the composition root with [create] and close it when the
 * application stops. Its ports are a [Clock], a [Random] and a [FiberExecutor]. There is no global runtime.
 */
public interface EffectRuntime : AutoCloseable {
    /**
     * Runs [effect] as the root fiber on the calling thread and returns its [Exit]. It never throws. Interrupting the
     * calling thread interrupts the fiber, and the thread's interrupt flag is set again when this returns. Effect TS
     * calls this `runSyncExit`.
     */
    public fun <A, E> runExit(effect: Effect<A, E>): Exit<A, E>

    /**
     * Starts [effect] on a new fiber from the [FiberExecutor] and returns its [Fiber] at once. The fiber runs until it
     * ends or until the runtime closes.
     */
    public fun <A, E> runFork(effect: Effect<A, E>): Fiber<A, E>

    /**
     * Runs [effect] as the root fiber on the calling thread and returns a success as `Success` and a typed failure as
     * `Failure`. A defect or an interruption throws [FiberFailure], and so does a cause that holds a typed failure
     * beside a defect. Sequential code keeps the caller's transaction, security context and MDC, because it runs on
     * the caller's thread. Forked work runs on other threads.
     *
     * ```kotlin
     * val result: Result<Order.Refunded, CheckoutError> = runtime.runSync(refundOrder.handle(id))
     * ```
     */
    public fun <A, E> runSync(effect: Effect<A, E>): Result<A, E> = when (val exit = runExit(effect)) {
        is Exit.Success -> Success(exit.value)
        is Exit.Failure -> when (val error = exit.cause.findError()) {
            is Success -> Failure(error.value)
            is Failure -> throw FiberFailure(exit.cause)
        }
    }

    /**
     * Starts [effect] on a new fiber and returns a future of its result. A success or a typed failure completes the
     * future normally. A defect or an interruption completes it exceptionally with [FiberFailure]. Cancelling the
     * future interrupts the fiber. Effect TS calls this `runPromise`.
     */
    public fun <A, E> runFuture(effect: Effect<A, E>): CompletableFuture<Result<A, E>>

    /**
     * Interrupts every fiber started by [runFork] or [Effect.forkDaemon] and waits for them to end. Effect TS calls
     * this `dispose`.
     */
    override fun close()

    /** Creates runtimes. */
    public companion object {
        /**
         * Creates a runtime with the given ports. Every effect marked with [named] is wrapped by [interceptors], the
         * first one outermost. [reporters] are told about failures that nobody would otherwise see.
         */
        public fun create(
            clock: Clock = Clock.system(),
            random: Random = Random.system(),
            executor: FiberExecutor = FiberExecutor.virtualThreads(),
            interceptors: List<Interceptor> = emptyList(),
            reporters: List<FailureReporter> = emptyList(),
        ): EffectRuntime = LiveRuntime(clock, random, executor, FiberObserver.None, interceptors, reporters)

        /** Creates a runtime that reports fiber events to [observer]. For `effect-test` and integrations. */
        @InternalEffectApi
        public fun create(
            clock: Clock,
            random: Random,
            executor: FiberExecutor,
            observer: FiberObserver,
            interceptors: List<Interceptor> = emptyList(),
            reporters: List<FailureReporter> = emptyList(),
        ): EffectRuntime = LiveRuntime(clock, random, executor, observer, interceptors, reporters)
    }
}

/**
 * A handle to a running fiber. A fiber is a thread. [Effect.fork], [Effect.forkDaemon], [forkIn] and
 * [EffectRuntime.runFork] create one.
 */
public interface Fiber<out A, out E> {
    /** The fiber's identity, which interruption causes name. */
    public val id: FiberId

    /** Waits for the fiber to end and succeeds with its [Exit]. It never fails. */
    public fun await(): Effect<Exit<A, E>, Nothing>

    /**
     * Waits for the fiber to end and ends the same way. Its typed failure or defect becomes the joiner's. An
     * interrupted fiber gives an ordinary failure with an interruption cause, which [catchCause] can recover.
     */
    public fun join(): Effect<A, E>

    /**
     * Interrupts the fiber, waits until its finalizers have run, and succeeds with its [Exit]. A fiber that has
     * already ended keeps its exit. Calling it twice is harmless.
     */
    public fun interrupt(): Effect<Exit<A, E>, Nothing>

    /** Requests interruption and returns without waiting for the fiber's finalizers. */
    public fun interruptFork(): Effect<Unit, Nothing>

    /** Reports whether the fiber is still running or has ended with an [Exit]. Effect TS calls this `poll`. */
    public fun status(): Effect<FiberStatus<A, E>, Nothing>

    /** Operators over several fibers. */
    public companion object {
        /** Joins the fibers in order and collects their values. It fails with the failure of the first failing fiber it joins. */
        public fun <A, E> joinAll(fibers: Iterable<Fiber<A, E>>): Effect<List<A>, E> =
            Effect.forEach(fibers) { it.join() }

        /** Waits for every fiber in order and collects their exits. It never fails. */
        public fun <A, E> awaitAll(fibers: Iterable<Fiber<A, E>>): Effect<List<Exit<A, E>>, Nothing> =
            Effect.forEach(fibers) { it.await() }

        /** Interrupts every fiber, then waits until all of them have run their finalizers. */
        public fun <A, E> interruptAll(fibers: Iterable<Fiber<A, E>>): Effect<Unit, Nothing> =
            Effect.forEach(fibers) { it.interruptFork() }.andThen(awaitAll(fibers)).asUnit()
    }
}
