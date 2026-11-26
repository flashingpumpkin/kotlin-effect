@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.CompletionStage
import kotlin.time.Duration

/**
 * A description of a computation that succeeds with an [A] or fails with a typed error [E]. It can also end in a
 * defect, which is an unexpected throw, or in interruption.
 *
 * Building an effect runs nothing. An [EffectRuntime] runs it, and running the same value twice runs it twice. Build
 * one with [effect] and `bind()`, or with the constructors on the companion object, and compose it with operators
 * such as [flatMap], [catch] and [retry].
 */
public sealed class Effect<out A, out E> {
    /**
     * Transforms the success value with [f]. A typed failure, a defect or an interruption passes through unchanged,
     * and a throw inside [f] is a defect.
     */
    public fun <B> map(f: (A) -> B): Effect<B, E> = FlatMap(this) { Succeed(f(it)) }

    /**
     * Transforms every typed error in the cause with [f]. A success passes through, and the defects and interruptions
     * in the cause stay as they are.
     */
    public fun <E2> mapError(f: (E) -> E2): Effect<A, E2> = Fold(this, { Fail(it.map(f)) }, { Succeed(it) })

    /** Transforms the typed errors with [onFailure] and the success value with [onSuccess]. Defects pass through. */
    public fun <B, E2> mapBoth(onFailure: (E) -> E2, onSuccess: (A) -> B): Effect<B, E2> =
        Fold(this, { Fail(it.map(onFailure)) }, { Succeed(onSuccess(it)) })

    /** Discards the success value and succeeds with [Unit]. A failure passes through. Effect TS calls this `asVoid`. */
    public fun asUnit(): Effect<Unit, E> = map { }

    /**
     * Swaps the success and the typed failure. A typed error becomes the success value and the success value becomes
     * the typed error. A defect stays a defect.
     */
    public fun flip(): Effect<E, A> = Fold(
        this,
        { cause ->
            when (val error = cause.findError()) {
                is Success -> Succeed(error.value)
                is Failure -> Fail(error.reason)
            }
        },
        { Fail(Cause.fail(it)) },
    )

    /**
     * Succeeds with the [Exit] of this effect, whatever it was. The returned effect has no typed failure, and it
     * captures defects and interruption as well. While the fiber is being interrupted from outside, the interruption
     * still ends it.
     */
    public fun exit(): Effect<Exit<A, E>, Nothing> = Fold(this, { Succeed(Exit.Failure(it)) }, { Succeed(Exit.Success(it)) })

    /**
     * Succeeds with a result4k [Result] that holds the success value or the typed error. A defect or an interruption
     * passes through. Effect TS 3 calls this `either`.
     */
    public fun result(): Effect<Result<A, E>, Nothing> = Fold(
        this,
        { cause ->
            when (val error = cause.findError()) {
                is Success -> Succeed(Failure(error.value))
                is Failure -> Fail(error.reason)
            }
        },
        { Succeed(Success(it)) },
    )

    /**
     * Exposes the whole [Cause] as the typed error, so typed operators can see defects and interruptions. Undo it
     * with [unsandbox].
     */
    public fun sandbox(): Effect<A, Cause<E>> = Fold(this, { Fail(Cause.fail(it)) }, { Succeed(it) })

    /** Discards the success value and any typed failure and succeeds with [Unit]. A defect still passes through. */
    public fun ignore(): Effect<Unit, Nothing> = result().asUnit()

    /**
     * Turns a typed failure into a defect. A [Throwable] error becomes the defect itself. Any other error becomes an
     * [IllegalStateException] that names it.
     */
    public fun orDie(): Effect<A, Nothing> = orDieWith { error ->
        if (error is Throwable) error else IllegalStateException("Effect failed with $error")
    }

    /** Turns a typed failure into a defect built by [toDefect]. */
    public fun orDieWith(toDefect: (E) -> Throwable): Effect<A, Nothing> = Fold(
        this,
        { cause ->
            when (val error = cause.findError()) {
                is Success -> Fail(Cause.die(toDefect(error.value)))
                is Failure -> Fail(error.reason)
            }
        },
        { Succeed(it) },
    )

    /**
     * Makes this effect interruptible, even inside an uninterruptible region. It opens a hole in the region for this
     * effect only.
     */
    public fun interruptible(): Effect<A, E> = InterruptStatus(InterruptMode.Interruptible, this)

    /**
     * Runs this effect without interruption. An interruption that arrives meanwhile is deferred, not dropped. It is
     * raised where the region ends, before the next step runs, and it does not undo what the region did.
     */
    public fun uninterruptible(): Effect<A, E> = InterruptStatus(InterruptMode.Uninterruptible, this)

    /**
     * Starts this effect on a new child fiber and succeeds at once with its [Fiber]. The child runs on another thread
     * from the runtime's [FiberExecutor] and starts interruptible. When the parent ends, it interrupts the child and
     * waits for it. The failure of a child that is never joined does not change the parent's exit. Effect TS 4 calls
     * this `forkChild`.
     */
    public fun fork(): Effect<Fiber<A, E>, Nothing> = WithFiber { parent -> Sync { parent.fork(this, ForkKind.Child) as Fiber<A, E> } }

    /**
     * Starts this effect on a new fiber that outlives the fiber that forked it. The fiber runs until it ends or until
     * the runtime closes, which interrupts it and waits for it. Effect TS 4 calls this `forkDetach`.
     */
    public fun forkDaemon(): Effect<Fiber<A, E>, Nothing> = WithFiber { parent -> Sync { parent.fork(this, ForkKind.Daemon) as Fiber<A, E> } }

    /** Sleeps for [duration] on the runtime clock and then runs this effect. */
    public fun delay(duration: Duration): Effect<A, E> = FlatMap(sleep(duration)) { this }

    /** Runs this effect again after every success. It ends only with the first failure, defect or interruption. */
    public fun forever(): Effect<Nothing, E> = FlatMap(this) { forever() }

    /** Constructors for effects. Operators over several effects, such as [all] and [forEach], are extensions on it. */
    public companion object {
        /** Succeeds with [Unit]. Effect TS calls this `void`. */
        public val unit: Effect<Unit, Nothing> = Succeed(Unit)

        /** Never ends on its own. Interruption ends it. */
        public val never: Effect<Nothing, Nothing> = Async { unit }

        /** Gives up the current thread's turn with [Thread.yield] and then succeeds. */
        public val yieldNow: Effect<Unit, Nothing> = Sync { Thread.yield() }

        /**
         * Fails with an interruption by the current fiber. [catchCause] can recover it like any other cause. Left
         * unrecovered, it ends the fiber as interrupted.
         */
        public val interrupt: Effect<Nothing, Nothing> = WithFiber { fiber -> Fail(Cause.interrupt(fiber.id)) }

        /** Succeeds with the [FiberId] of the fiber that runs it. */
        public val fiberId: Effect<FiberId, Nothing> = WithFiber { fiber -> Succeed(fiber.id) }

        /**
         * Succeeds with [value]. Effect TS calls this `succeed`.
         *
         * ```kotlin
         * val answer: Effect<Int, Nothing> = Effect.success(42)
         * ```
         */
        public fun <A> success(value: A): Effect<A, Nothing> = Succeed(value)

        /**
         * Fails with the typed error [error]. Typed recovery such as [catch] and [retry] sees it.
         *
         * ```kotlin
         * val missing: Effect<Nothing, OrderError> = Effect.fail(OrderError.NotFound(id))
         * ```
         */
        public fun <E> fail(error: E): Effect<Nothing, E> = Fail(Cause.fail(error))

        /** Fails with [cause] unchanged, which can hold typed errors, defects and interruptions together. */
        public fun <E> failCause(cause: Cause<E>): Effect<Nothing, E> = Fail(cause)

        /** Ends with the defect [defect]. Typed recovery never sees it. [catchDefect] and [catchCause] do. */
        public fun die(defect: Throwable): Effect<Nothing, Nothing> = Fail(Cause.die(defect))

        /**
         * Runs [block] on the fiber's thread each time the effect runs and succeeds with its value. A throw inside
         * [block] is a defect, not a typed error. An [InterruptedException] is interruption. Use [attempt] when the
         * block can throw an exception the caller should handle.
         *
         * ```kotlin
         * val size: Effect<Int, Nothing> = Effect.sync { cache.size }
         * ```
         */
        public fun <A> sync(block: () -> A): Effect<A, Nothing> = Sync(block)

        /**
         * Runs [block] and turns a thrown [Exception] into a typed error. An [Error] is not caught and becomes a
         * defect. An [InterruptedException] is interruption. Effect TS calls this `try`.
         *
         * ```kotlin
         * val rows: Effect<List<Row>, Throwable> = Effect.attempt { jdbc.query(sql) }
         * ```
         */
        public fun <A> attempt(block: () -> A): Effect<A, Throwable> = attempt({ it }, block)

        /**
         * Runs [block] and turns a thrown [Exception] into the typed error built by [onThrow]. An [Error] is not
         * caught and becomes a defect, as does a throw inside [onThrow]. An [InterruptedException] is interruption.
         * Effect TS calls this `try`.
         *
         * ```kotlin
         * val rows: Effect<List<Row>, DbError> = Effect.attempt(::toDbError) { jdbc.query(sql) }
         * ```
         */
        public fun <A, E> attempt(onThrow: (Throwable) -> E, block: () -> A): Effect<A, E> = Defer {
            try {
                Succeed(block())
            } catch (thrown: Exception) {
                if (thrown is InterruptedException) throw thrown
                Fail(Cause.fail(onThrow(thrown)))
            }
        }

        /**
         * Builds the effect with [block] each time it runs. A throw inside [block] is a defect. Effect TS calls this
         * `suspend`.
         */
        public fun <A, E> defer(block: () -> Effect<A, E>): Effect<A, E> = Defer(block)

        /**
         * Waits for a callback-based API. [register] receives a `resume` function to call with the outcome, from any
         * thread. The first call to `resume` wins and later calls are ignored. [register] returns the effect that
         * cancels the operation, which runs when the waiting fiber is interrupted. Effect TS 3 calls this `async`.
         */
        public fun <A, E> callback(register: (resume: (Effect<A, E>) -> Unit) -> Effect<Any?, Nothing>): Effect<A, E> =
            Async(register)

        /**
         * Waits for the [CompletionStage] that [block] returns and succeeds with its value. A failed stage is a
         * defect, with any [java.util.concurrent.CompletionException] unwrapped. Interruption cancels the future.
         * [block] is called each time the effect runs. Use [attemptFuture] to get the failure as a typed error.
         * Effect TS calls this `promise`.
         *
         * ```kotlin
         * val response: Effect<HttpResponse<String>, Nothing> =
         *     Effect.future { httpClient.sendAsync(request, BodyHandlers.ofString()) }
         * ```
         */
        public fun <A> future(block: () -> CompletionStage<A>): Effect<A, Nothing> =
            attemptFuture(block).orDieWith { it }

        /**
         * Waits for the [CompletionStage] that [block] returns. A failed stage, or a throw from [block], becomes the
         * typed error, with any [java.util.concurrent.CompletionException] unwrapped. Interruption cancels the
         * future. Effect TS calls this `tryPromise`.
         */
        public fun <A> attemptFuture(block: () -> CompletionStage<A>): Effect<A, Throwable> =
            attempt { block().toCompletableFuture() }.flatMap { future ->
                Async { resume ->
                    future.whenComplete { value, thrown ->
                        if (thrown == null) resume(Succeed(value)) else resume(Fail(Cause.fail(unwrapCompletion(thrown))))
                    }
                    Sync { future.cancel(true) }
                }
            }

        /** Like the other [attemptFuture], and maps the failure into a typed error with [onThrow]. */
        public fun <A, E> attemptFuture(onThrow: (Throwable) -> E, block: () -> CompletionStage<A>): Effect<A, E> =
            attemptFuture(block).mapError(onThrow)

        /** Succeeds with the value of a result4k `Success` or fails with the reason of a `Failure`. */
        public fun <A, E> fromResult(result: Result<A, E>): Effect<A, E> = when (result) {
            is Success -> Succeed(result.value)
            is Failure -> Fail(Cause.fail(result.reason))
        }

        /**
         * Succeeds with [value] when it is not null. Otherwise fails with the error from [onNull], which is built
         * only when the effect runs. Meant for values that arrive from Java.
         */
        public fun <A : Any, E> fromNullable(value: A?, onNull: () -> E): Effect<A, E> =
            if (value == null) Defer { Fail(Cause.fail(onNull())) } else Succeed(value)

        /** Ends the way [exit] says. A success succeeds and a failure fails with its whole cause. */
        public fun <A, E> done(exit: Exit<A, E>): Effect<A, E> = when (exit) {
            is Exit.Success -> Succeed(exit.value)
            is Exit.Failure -> Fail(exit.cause)
        }

        /** Waits for [duration] on the runtime's [Clock]. Interruption ends the wait. */
        public fun sleep(duration: Duration): Effect<Unit, Nothing> = WithFiber { fiber -> fiber.runtime.clock.sleep(duration) }

        /** Reads the current instant from the runtime's [Clock] when the effect runs. */
        public fun now(): Effect<Instant, Nothing> = WithFiber { fiber -> Sync { fiber.runtime.clock.instant() } }

        /** Reads the current time from the runtime's [Clock] as milliseconds since the epoch. */
        public fun currentTimeMillis(): Effect<Long, Nothing> = now().map { it.toEpochMilli() }

        /** Reads the runtime's [Clock.nanoTime], for measuring elapsed time. */
        public fun nanoTime(): Effect<Long, Nothing> = WithFiber { fiber -> Sync { fiber.runtime.clock.nanoTime() } }

        /**
         * Draws from the runtime's [Random] with [f] when the effect runs. A runtime built with [Random.seeded] gives
         * the same draws on every run of the program.
         */
        public fun <A> random(f: (Random) -> A): Effect<A, Nothing> = WithFiber { fiber -> Sync { f(fiber.runtime.random) } }

        /**
         * Runs the effect that [f] builds without interruption. [f] receives a [Restore] that makes a part of it as
         * interruptible as the code around the mask was. Use it to acquire a resource and register its release in one
         * region, while the work between them stays interruptible.
         */
        public fun <A, E> uninterruptibleMask(f: (Restore) -> Effect<A, E>): Effect<A, E> = Mask(InterruptMode.Uninterruptible, f)

        /**
         * Runs the effect that [f] builds as interruptible. Inside it, the [Restore] given to [f] runs an effect with
         * the interruptibility that was in force outside, so a part that must not be cut short stays protected when
         * the caller asked for that.
         */
        public fun <A, E> interruptibleMask(f: (Restore) -> Effect<A, E>): Effect<A, E> = Mask(InterruptMode.Interruptible, f)

        private fun unwrapCompletion(thrown: Throwable): Throwable =
            if (thrown is java.util.concurrent.CompletionException && thrown.cause != null) thrown.cause!! else thrown
    }
}

/**
 * Given by [Effect.uninterruptibleMask] and [Effect.interruptibleMask]. It gives an effect back the interruptibility that was in force outside the
 * mask. Inside an outer uninterruptible region, the restored effect stays uninterruptible.
 */
public interface Restore {
    /** Runs [effect] with the interruptibility in force outside the mask. */
    public operator fun <A, E> invoke(effect: Effect<A, E>): Effect<A, E>
}

internal enum class InterruptMode { Interruptible, Uninterruptible }

internal class Succeed<out A>(val value: A) : Effect<A, Nothing>()

internal class Fail<out E>(val cause: Cause<E>) : Effect<Nothing, E>()

internal class Sync<out A>(val block: () -> A) : Effect<A, Nothing>()

internal object Unkeyed

internal class Blocking<out A>(val key: Any = Unkeyed, val block: () -> A) : Effect<A, Nothing>()

internal class Defer<out A, out E>(val block: () -> Effect<A, E>) : Effect<A, E>()

internal class FlatMap<A, out B, out E>(val self: Effect<A, E>, val f: (A) -> Effect<B, E>) : Effect<B, E>()

internal class Fold<A, E, out B, out E2>(
    val self: Effect<A, E>,
    val onFailure: (Cause<E>) -> Effect<B, E2>,
    val onSuccess: (A) -> Effect<B, E2>,
) : Effect<B, E2>()

internal class Async<A, E>(val register: ((Effect<A, E>) -> Unit) -> Effect<Any?, Nothing>) : Effect<A, E>()

internal class InterruptStatus<out A, out E>(val mode: InterruptMode, val effect: Effect<A, E>) : Effect<A, E>()

internal class Mask<out A, out E>(val mode: InterruptMode, val f: (Restore) -> Effect<A, E>) : Effect<A, E>()

internal class WithFiber<out A, out E>(val f: (FiberRuntime) -> Effect<A, E>) : Effect<A, E>()

internal class Region<out A, out E>(
    val token: Any,
    val effect: Effect<A, E>,
    val onInterrupted: () -> Effect<A, E>,
) : Effect<A, E>()
