package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Runs this effect, then passes its success value to [f] and runs the effect [f] returns. A failure ends the chain
 * and [f] never runs. A throw inside [f] is a defect. The error type widens to the common supertype of both sides.
 *
 * ```kotlin
 * val reserved: Effect<Reservation, CheckoutError> =
 *     customers.find(id).flatMap { customer -> inventory.reserve(customer.cart) }
 * ```
 */
public fun <A, E, B> Effect<A, E>.flatMap(f: (A) -> Effect<B, E>): Effect<B, E> = FlatMap(this, f)

/** Runs this effect and then [next], and keeps the value of [next]. A failure of this effect skips [next]. */
public fun <A, E, B> Effect<A, E>.andThen(next: Effect<B, E>): Effect<B, E> = FlatMap(this) { next }

/** Runs the effect that this effect succeeds with. */
public fun <A, E> Effect<Effect<A, E>, E>.flatten(): Effect<A, E> = FlatMap(this) { it }

/** Runs [f] on the success value and keeps the original value. A failure of [f] fails the whole effect. */
public fun <A, E> Effect<A, E>.tap(f: (A) -> Effect<Any?, E>): Effect<A, E> = FlatMap(this) { value -> f(value).map { value } }

/**
 * Runs this effect and [that] and pairs their values. Sequentially by default, it stops at the first failure and does
 * not run [that]. With another [Concurrency], the two run on child fibers as [Effect.all] runs them.
 */
public fun <A, E, B> Effect<A, E>.zip(that: Effect<B, E>, concurrency: Concurrency = Concurrency.Sequential): Effect<Pair<A, B>, E> =
    Effect.all(this, that, concurrency)

/** Like [zip], and combines the two values with [combine]. */
public fun <A, E, B, C> Effect<A, E>.zipWith(
    that: Effect<B, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B) -> C,
): Effect<C, E> = Effect.all(this, that, concurrency).map { (left, right) -> combine(left, right) }

/** Moves the typed error into the success channel, for an effect whose error and value have the same type. */
public fun <A> Effect<A, A>.merge(): Effect<A, Nothing> = catch { Effect.success(it) }

/** Keeps a success value that passes [predicate]. A value that does not pass fails with the typed error from [onFalse]. */
public fun <A, E> Effect<A, E>.filterOrFail(predicate: (A) -> Boolean, onFalse: (A) -> E): Effect<A, E> =
    FlatMap(this) { value -> if (predicate(value)) Succeed(value) else Fail(Cause.fail(onFalse(value))) }

/** Keeps a success value that passes [predicate]. A value that does not pass is replaced by the effect from [orElse]. */
public fun <A, E> Effect<A, E>.filterOrElse(predicate: (A) -> Boolean, orElse: (A) -> Effect<A, E>): Effect<A, E> =
    FlatMap(this) { value -> if (predicate(value)) Succeed(value) else orElse(value) }

/** Keeps a success value that passes [predicate]. A value that does not pass becomes the defect from [defect]. */
public fun <A, E> Effect<A, E>.filterOrDie(predicate: (A) -> Boolean, defect: (A) -> Throwable): Effect<A, E> =
    FlatMap(this) { value -> if (predicate(value)) Succeed(value) else Fail(Cause.die(defect(value))) }

/**
 * Continues with [onSuccess] or with [onFailure], which sees the whole [Cause], defects and interruptions included.
 * While the fiber is being interrupted from outside, [onFailure] does not run.
 */
public fun <A, E, B, E2> Effect<A, E>.matchCauseEffect(
    onFailure: (Cause<E>) -> Effect<B, E2>,
    onSuccess: (A) -> Effect<B, E2>,
): Effect<B, E2> = Fold(this, onFailure, onSuccess)

/** Folds the success value or the whole [Cause] into a success value. Defects and interruptions reach [onFailure]. */
public fun <A, E, B> Effect<A, E>.matchCause(onFailure: (Cause<E>) -> B, onSuccess: (A) -> B): Effect<B, Nothing> =
    Fold(this, { Succeed(onFailure(it)) }, { Succeed(onSuccess(it)) })

/**
 * Continues with [onSuccess] or, on a typed failure, with [onFailure]. A defect or an interruption passes through.
 * A failure of the chosen effect is the result's failure.
 */
public fun <A, E, B, E2> Effect<A, E>.matchEffect(
    onFailure: (E) -> Effect<B, E2>,
    onSuccess: (A) -> Effect<B, E2>,
): Effect<B, E2> = Fold(this, { cause -> recoverTyped(cause, onFailure) }, onSuccess)

/** Folds the success value or the typed error into a success value. A defect or an interruption passes through. */
public fun <A, E, B> Effect<A, E>.match(onFailure: (E) -> B, onSuccess: (A) -> B): Effect<B, Nothing> =
    matchEffect({ Succeed(onFailure(it)) }, { Succeed(onSuccess(it)) })

/**
 * Recovers from a typed failure with the effect [handler] returns, which may fail with another error type. [handler]
 * sees typed errors only. A defect or an interruption passes through, and so does a typed error that sits beside a
 * defect, which turns into a defect. A throw inside [handler] is a defect. Effect TS 3 calls this `catchAll`.
 *
 * ```kotlin
 * val sku: Effect<Sku, Nothing> = inventory.reserve(line).map { it.sku }.catch { Effect.success(fallbackSku) }
 * ```
 */
public fun <A, E, E2> Effect<A, E>.catch(handler: (E) -> Effect<A, E2>): Effect<A, E2> =
    Fold(this, { cause -> recoverTyped(cause, handler) }, { Succeed(it) })

/** Recovers with [handler] from a typed error that matches [predicate]. Any other outcome passes through unchanged. */
public fun <A, E> Effect<A, E>.catchIf(predicate: (E) -> Boolean, handler: (E) -> Effect<A, E>): Effect<A, E> =
    Fold(this, { cause -> recoverSameType(cause) { error -> if (predicate(error)) handler(error) else Fail(cause) } }, { Succeed(it) })

/**
 * Recovers with [handler] from a typed error of the subtype [X], such as one case of a sealed error. Other errors pass
 * through. The error type stays [E], because Kotlin cannot subtract a type. Effect TS calls this `catchTag`.
 */
public inline fun <A, E, reified X : E & Any> Effect<A, E>.catchOnly(noinline handler: (X) -> Effect<A, E>): Effect<A, E> =
    catchIf({ it is X }) { handler(it as X) }

/**
 * Recovers from any failure with [handler], which sees the whole [Cause]. That includes defects and a self
 * interruption. While the fiber is being interrupted from outside, [handler] does not run. Effect TS 3 calls this
 * `catchAllCause`.
 */
public fun <A, E, E2> Effect<A, E>.catchCause(handler: (Cause<E>) -> Effect<A, E2>): Effect<A, E2> =
    Fold(this, handler) { Succeed(it) }

/**
 * Recovers from a defect with [handler], which receives the first defect in the cause. A typed failure or an
 * interruption passes through. Effect TS 3 calls this `catchAllDefect`.
 */
public fun <A, E> Effect<A, E>.catchDefect(handler: (Throwable) -> Effect<A, E>): Effect<A, E> =
    Fold(this, { cause -> if (cause.hasDies()) handler(cause.defects.first()) else Fail(cause) }, { Succeed(it) })

/** Reverses [Effect.sandbox]. The [Cause] held as the typed error becomes the effect's cause again. */
public fun <A, E> Effect<A, Cause<E>>.unsandbox(): Effect<A, E> = Fold(
    this,
    { cause ->
        when (val inner = cause.findError()) {
            is Success -> Fail(inner.value)
            is Failure -> Fail(inner.reason)
        }
    },
    { Succeed(it) },
)

/**
 * Runs [f] on a typed error and keeps the original failure. A success, a defect or a cause that holds a defect passes
 * through without running [f]. A failure of [f] replaces the original error.
 */
public fun <A, E> Effect<A, E>.tapError(f: (E) -> Effect<Any?, E>): Effect<A, E> =
    Fold(this, { cause -> recoverSameType(cause) { error -> FlatMap(f(error)) { Fail(cause) } } }, { Succeed(it) })

/** Runs [f] on the whole [Cause] of any failure and keeps that cause. Effect TS 3 calls this `tapErrorCause`. */
public fun <A, E> Effect<A, E>.tapCause(f: (Cause<E>) -> Effect<Any?, E>): Effect<A, E> =
    Fold(this, { cause -> FlatMap(f(cause)) { Fail(cause) } }, { Succeed(it) })

/** Runs [f] on the first defect of a failure that holds one and keeps the cause. Other outcomes pass through. */
public fun <A, E> Effect<A, E>.tapDefect(f: (Throwable) -> Effect<Any?, E>): Effect<A, E> =
    Fold(this, { cause -> if (cause.hasDies()) FlatMap(f(cause.defects.first())) { Fail(cause) } else Fail(cause) }, { Succeed(it) })

/** Runs [onFailure] on a typed error or [onSuccess] on the success value, and keeps the outcome. */
public fun <A, E> Effect<A, E>.tapBoth(onFailure: (E) -> Effect<Any?, E>, onSuccess: (A) -> Effect<Any?, E>): Effect<A, E> =
    tapError(onFailure).tap(onSuccess)

/**
 * Runs the effects one after another until one succeeds, and does not run the rest. A typed failure moves on to the
 * next effect. A defect stops the search. When every effect fails, the result fails with the last error.
 */
public fun <A, E> Effect.Companion.firstSuccessOf(first: Effect<A, E>, vararg rest: Effect<A, E>): Effect<A, E> =
    rest.fold(first) { attempt, fallback -> attempt.catch { fallback } }

/**
 * Runs [cleanup] with the [Exit] of this effect, however it ends. [cleanup] runs without interruption. When the fiber
 * is interrupted before it enters this effect, [cleanup] does not run. A failure of [cleanup] is added to the
 * effect's cause, or replaces a success.
 */
public fun <A, E> Effect<A, E>.onExit(cleanup: (Exit<A, E>) -> Effect<Any?, Nothing>): Effect<A, E> =
    Effect.uninterruptibleMask { restore ->
        FlatMap(restore(this).exit()) { exit -> finishWith(exit, Defer { cleanup(exit) }) }
    }

/**
 * Runs [finalizer] after this effect on success, typed failure, defect and interruption. The finalizer runs without
 * interruption, as [onExit] describes.
 */
public fun <A, E> Effect<A, E>.ensuring(finalizer: Effect<Any?, Nothing>): Effect<A, E> = onExit { finalizer }

/**
 * Runs this effect and then waits for every fiber it forked as a child, before it succeeds or fails with its own
 * outcome. Fibers forked as daemons or into a scope are not waited for.
 */
public fun <A, E> Effect<A, E>.awaitAllChildren(): Effect<A, E> = WithFiber { fiber ->
    val known = fiber.childrenNow()
    ensuring(fiber.awaitChildrenExcept(known))
}

/** Runs [cleanup] with the cause when this effect fails, dies or is interrupted, and not when it succeeds. */
public fun <A, E> Effect<A, E>.onError(cleanup: (Cause<E>) -> Effect<Any?, Nothing>): Effect<A, E> = onExit { exit ->
    when (exit) {
        is Exit.Success -> Effect.unit
        is Exit.Failure -> cleanup(exit.cause)
    }
}

/** Runs [cleanup] only when this effect ends in interruption. */
public fun <A, E> Effect<A, E>.onInterrupt(cleanup: Effect<Any?, Nothing>): Effect<A, E> =
    onError { cause -> if (cause.hasInterrupts()) cleanup else Effect.unit }

/**
 * Acquires a resource, uses it and releases it. [acquire] and [release] run without interruption, and [use] runs as
 * interruptible as the caller. [release] runs with the [Exit] of [use] whenever [acquire] succeeded. It does not run
 * when [acquire] fails. An interruption during [acquire] still releases what it acquired, without running [use].
 */
public fun <A, E, B> Effect.Companion.acquireUseRelease(
    acquire: Effect<A, E>,
    use: (A) -> Effect<B, E>,
    release: (A, Exit<B, E>) -> Effect<Any?, Nothing>,
): Effect<B, E> = uninterruptibleMask { restore ->
    FlatMap(acquire) { resource ->
        FlatMap(restore(Defer { use(resource) }).exit()) { exit -> finishWith(exit, Defer { release(resource, exit) }) }
    }
}

/** Like the other [acquireUseRelease], with a [release] that does not need the exit of [use]. */
public fun <A, E, B> Effect.Companion.acquireUseRelease(
    acquire: Effect<A, E>,
    use: (A) -> Effect<B, E>,
    release: (A) -> Effect<Any?, Nothing>,
): Effect<B, E> = acquireUseRelease(acquire, use) { resource, _ -> release(resource) }

/** Measures how long this effect took on the runtime's [Clock] and pairs the duration with the success value. */
public fun <A, E> Effect<A, E>.timed(): Effect<Pair<Duration, A>, E> =
    FlatMap(Effect.nanoTime()) { started ->
        FlatMap(this) { value -> Effect.nanoTime().map { finished -> (finished - started).nanoseconds to value } }
    }

/**
 * Runs this effect [times] times in sequence and collects the values. It stops at the first failure. Effect TS calls
 * this `replicateEffect`.
 */
public fun <A, E> Effect<A, E>.replicate(times: Int): Effect<List<A>, E> = Effect.forEach(1..times) { this }

internal fun <A, E> finishWith(exit: Exit<A, E>, finalizer: Effect<Any?, Nothing>): Effect<A, E> =
    FlatMap(finalizer.exit()) { finalized ->
        when (finalized) {
            is Exit.Success -> Effect.done(exit)
            is Exit.Failure -> when (exit) {
                is Exit.Success -> Fail(finalized.cause)
                is Exit.Failure -> Fail(exit.cause.combine(finalized.cause))
            }
        }
    }

private fun <E, B> recoverSameType(cause: Cause<E>, handler: (E) -> Effect<B, E>): Effect<B, E> =
    when (val error = cause.findError()) {
        is Success -> handler(error.value)
        is Failure -> Fail(cause)
    }

private fun <E, B, E2> recoverTyped(cause: Cause<E>, handler: (E) -> Effect<B, E2>): Effect<B, E2> =
    when (val error = cause.findError()) {
        is Success -> handler(error.value)
        is Failure -> Fail(error.reason)
    }
