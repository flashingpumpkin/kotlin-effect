@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map
import dev.forkhandles.result4k.mapFailure

/**
 * An [error] and the [path] to the part of the input it is about, outermost segment first. A path such as
 * `["tiers", "2", "upTo"]` lets a caller show the error beside the field that caused it.
 *
 * @property path Where the error is, outermost segment first.
 * @property error What is wrong there.
 */
public data class Issue<out E>(val path: List<String>, val error: E) {
    /** The path joined with dots, or an empty string for an issue about the whole input. */
    val location: String get() = path.joinToString(".")
}

/**
 * Says where a failure belongs: turns the error of this result into one [Issue] at [path]. Use it on the result of
 * checking a single field.
 */
public fun <A, E> Result<A, E>.at(vararg path: String): Result<A, NonEmptyList<Issue<E>>> =
    mapFailure { NonEmptyList.of(Issue(path.asList(), it)) }

/**
 * Says that issues found in a part belong inside [path]: puts [path] in front of the path of every issue. Use it on
 * the result of validating a nested object or one item of a list.
 */
public fun <A, E> Result<A, NonEmptyList<Issue<E>>>.within(vararg path: String): Result<A, NonEmptyList<Issue<E>>> =
    mapFailure { issues -> NonEmptyList(issues.head.under(path), issues.tail.map { it.under(path) }) }

private fun <E> Issue<E>.under(path: Array<out String>): Issue<E> = Issue(path.asList() + this.path, error)

/**
 * Applies [f] to every item and collects the values. Each failure is itself a list of errors, and the result fails
 * with all of them joined in item order. Use it over [validate] when the parts report issues of their own.
 */
public fun <T, A, E> validateAll(items: Iterable<T>, f: (T) -> Result<A, NonEmptyList<E>>): Result<List<A>, NonEmptyList<E>> {
    val results = items.map(f)
    val errors = results.filterIsInstance<Failure<NonEmptyList<E>>>().flatMap { it.reason }
    return if (errors.isEmpty()) Success(results.map { (it as Success<A>).value }) else Failure(NonEmptyList(errors.first(), errors.drop(1)))
}

private fun <E> joinAll(vararg results: Result<Any?, NonEmptyList<E>>): Result<List<Any?>, NonEmptyList<E>> = validateAll(results.asList()) { it }

/**
 * Combines two results whose failures are lists of errors. When any of them is a failure, the result fails with the
 * errors of all of them, joined in argument order. The overloads up to nine results behave the same way.
 */
public fun <A, B, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    combine: (A, B) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b).map { combine(it[0] as A, it[1] as B) }


/** Like the two-result [validateAll], for three results. */
public fun <A, B, C, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    combine: (A, B, C) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c).map { combine(it[0] as A, it[1] as B, it[2] as C) }


/** Like the two-result [validateAll], for four results. */
public fun <A, B, C, D, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    d: Result<D, NonEmptyList<E>>,
    combine: (A, B, C, D) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c, d).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D) }


/** Like the two-result [validateAll], for five results. */
public fun <A, B, C, D, F, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    d: Result<D, NonEmptyList<E>>,
    f: Result<F, NonEmptyList<E>>,
    combine: (A, B, C, D, F) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c, d, f).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F) }


/** Like the two-result [validateAll], for six results. */
public fun <A, B, C, D, F, G, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    d: Result<D, NonEmptyList<E>>,
    f: Result<F, NonEmptyList<E>>,
    g: Result<G, NonEmptyList<E>>,
    combine: (A, B, C, D, F, G) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c, d, f, g).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G) }


/** Like the two-result [validateAll], for seven results. */
public fun <A, B, C, D, F, G, H, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    d: Result<D, NonEmptyList<E>>,
    f: Result<F, NonEmptyList<E>>,
    g: Result<G, NonEmptyList<E>>,
    h: Result<H, NonEmptyList<E>>,
    combine: (A, B, C, D, F, G, H) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c, d, f, g, h).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H) }


/** Like the two-result [validateAll], for eight results. */
public fun <A, B, C, D, F, G, H, I, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    d: Result<D, NonEmptyList<E>>,
    f: Result<F, NonEmptyList<E>>,
    g: Result<G, NonEmptyList<E>>,
    h: Result<H, NonEmptyList<E>>,
    i: Result<I, NonEmptyList<E>>,
    combine: (A, B, C, D, F, G, H, I) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c, d, f, g, h, i).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I) }


/** Like the two-result [validateAll], for nine results. */
public fun <A, B, C, D, F, G, H, I, J, R, E> validateAll(
    a: Result<A, NonEmptyList<E>>,
    b: Result<B, NonEmptyList<E>>,
    c: Result<C, NonEmptyList<E>>,
    d: Result<D, NonEmptyList<E>>,
    f: Result<F, NonEmptyList<E>>,
    g: Result<G, NonEmptyList<E>>,
    h: Result<H, NonEmptyList<E>>,
    i: Result<I, NonEmptyList<E>>,
    j: Result<J, NonEmptyList<E>>,
    combine: (A, B, C, D, F, G, H, I, J) -> R,
): Result<R, NonEmptyList<E>> = joinAll(a, b, c, d, f, g, h, i, j).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I, it[8] as J) }
