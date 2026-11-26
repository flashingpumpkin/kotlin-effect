@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

/**
 * The capability to leave a block with a typed error [E]. A [result] block supplies one, and so does an [effect]
 * block, because a [Binder] is a [Raise]. A helper that can fail declares `context(_: Raise<E>)` and fails into its
 * caller's block. Using it after its block has ended throws an [IllegalStateException].
 */
@BinderDsl
public sealed interface Raise<in E> {
    /** Ends the enclosing block with [error]. */
    public fun raise(error: E): Nothing
}

/**
 * Builds a result4k [Result] from ordinary Kotlin, with no runtime and no effects. Inside the block, `bind()` on a
 * [Result] returns its value or ends the block with its failure, [raise] ends the block with an error, and [ensure]
 * does so when a condition does not hold. A throw inside the block propagates to the caller. Effect TS calls this
 * `Either.gen`.
 *
 * A failed `bind()` leaves the block through a control throwable, so catching `Throwable` around it swallows the
 * failure, while catching `Exception` does not.
 *
 * ```kotlin
 * fun quote(order: Order, rates: Rates): Result<Quote, QuoteError> = result {
 *     ensure(order.lines.isNotEmpty()) { QuoteError.EmptyOrder }
 *     val rate = rates.between(order.currency, rates.base).bind()
 *     Quote(order.total * rate)
 * }
 * ```
 */
public fun <A, E> result(block: context(Raise<E>) () -> A): Result<A, E> {
    val raise = ResultRaise<E>()
    return try {
        Success(block(raise))
    } catch (raised: Raised) {
        if (raised.owner === raise) Failure(raised.error as E) else throw raised
    } finally {
        raise.close()
    }
}

/**
 * Returns the value of this [Result], or ends the enclosing [result] or [effect] block with its failure. It exists
 * only where a [Raise] is in context.
 */
context(raising: Raise<E>)
public fun <A, E> Result<A, E>.bind(): A = when (this) {
    is Success -> value
    is Failure -> raising.raise(reason)
}

/** Ends the enclosing [result] or [effect] block with [error]. */
context(raising: Raise<E>)
public fun <E> raise(error: E): Nothing = raising.raise(error)

/** Ends the enclosing [result] or [effect] block with [error] unless [condition] holds. */
@OptIn(ExperimentalContracts::class)
context(raising: Raise<E>)
public inline fun <E> ensure(condition: Boolean, error: () -> E) {
    contract { returns() implies condition }
    if (!condition) raising.raise(error())
}

/** Returns [value], or ends the enclosing [result] or [effect] block with [error] when it is null. */
@OptIn(ExperimentalContracts::class)
context(raising: Raise<E>)
public inline fun <A : Any, E> ensureNotNull(value: A?, error: () -> E): A {
    contract { returns() implies (value != null) }
    return value ?: raising.raise(error())
}

internal class Raised(val owner: Any, val error: Any?) : Throwable(null, null, false, false)

internal class ResultRaise<E> : Raise<E> {
    private var open = true

    override fun raise(error: E): Nothing {
        check(open) { "raise() was called after its result block finished. Do not let a Raise escape its block." }
        throw Raised(this, error)
    }

    fun close() {
        open = false
    }
}

/**
 * Applies [f] to every item and collects the values. A failure does not stop the rest. When any item fails, the
 * result fails with every error in item order. This is the pure counterpart of [Effect.Companion.validate].
 */
public fun <T, A, E> validate(items: Iterable<T>, f: (T) -> Result<A, E>): Result<List<A>, NonEmptyList<E>> {
    val results = items.map(f)
    val errors = results.filterIsInstance<Failure<E>>().map { it.reason }
    return if (errors.isEmpty()) Success(results.map { (it as Success<A>).value }) else Failure(NonEmptyList(errors.first(), errors.drop(1)))
}

private fun <E> validateAll(vararg results: Result<Any?, E>): Result<List<Any?>, NonEmptyList<E>> = validate(results.asList()) { it }

/**
 * Combines two results of unlike types with [combine]. When any of them is a failure, the result fails with every
 * error in argument order. This is the pure counterpart of the two-effect [Effect.Companion.validate]. The overloads
 * up to nine results behave the same way.
 */
public fun <A, B, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    combine: (A, B) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b).map { combine(it[0] as A, it[1] as B) }

/** Like the two-result [validate], for three results. */
public fun <A, B, C, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    combine: (A, B, C) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c).map { combine(it[0] as A, it[1] as B, it[2] as C) }

/** Like the two-result [validate], for four results. */
public fun <A, B, C, D, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    d: Result<D, E>,
    combine: (A, B, C, D) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c, d).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D) }

/** Like the two-result [validate], for five results. */
public fun <A, B, C, D, F, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    d: Result<D, E>,
    f: Result<F, E>,
    combine: (A, B, C, D, F) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c, d, f).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F) }

/** Like the two-result [validate], for six results. */
public fun <A, B, C, D, F, G, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    d: Result<D, E>,
    f: Result<F, E>,
    g: Result<G, E>,
    combine: (A, B, C, D, F, G) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c, d, f, g).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G) }

/** Like the two-result [validate], for seven results. */
public fun <A, B, C, D, F, G, H, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    d: Result<D, E>,
    f: Result<F, E>,
    g: Result<G, E>,
    h: Result<H, E>,
    combine: (A, B, C, D, F, G, H) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c, d, f, g, h).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H) }

/** Like the two-result [validate], for eight results. */
public fun <A, B, C, D, F, G, H, I, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    d: Result<D, E>,
    f: Result<F, E>,
    g: Result<G, E>,
    h: Result<H, E>,
    i: Result<I, E>,
    combine: (A, B, C, D, F, G, H, I) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c, d, f, g, h, i).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I) }

/** Like the two-result [validate], for nine results. */
public fun <A, B, C, D, F, G, H, I, J, R, E> validate(
    a: Result<A, E>,
    b: Result<B, E>,
    c: Result<C, E>,
    d: Result<D, E>,
    f: Result<F, E>,
    g: Result<G, E>,
    h: Result<H, E>,
    i: Result<I, E>,
    j: Result<J, E>,
    combine: (A, B, C, D, F, G, H, I, J) -> R,
): Result<R, NonEmptyList<E>> = validateAll(a, b, c, d, f, g, h, i, j).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I, it[8] as J) }
