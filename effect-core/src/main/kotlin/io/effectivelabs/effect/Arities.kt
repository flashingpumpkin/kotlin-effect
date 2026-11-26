@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

/**
 * Runs two effects of unlike types and combines their values with [combine]. It fails fast as [forEach] does.
 * Sequentially, the first failure skips the effects after it. Under another [Concurrency], the first failure
 * interrupts the others and the operator waits for their cleanup. Effect TS spells this as `all` on a tuple.
 * The overloads up to nine effects behave the same way.
 */
public fun <A, B, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b), concurrency).map { combine(it[0] as A, it[1] as B) }

/** Like the two-effect [all] with [combine], for three effects. */
public fun <A, B, C, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C) }

/** Like the two-effect [all] with [combine], for four effects. */
public fun <A, B, C, D, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c, d), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D) }

/** Like the two-effect [all] with [combine], for five effects. */
public fun <A, B, C, D, F, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c, d, f), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F) }

/** Like the two-effect [all] with [combine], for six effects. */
public fun <A, B, C, D, F, G, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c, d, f, g), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G) }

/** Like the two-effect [all] with [combine], for seven effects. */
public fun <A, B, C, D, F, G, H, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    h: Effect<H, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G, H) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c, d, f, g, h), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H) }

/** Like the two-effect [all] with [combine], for eight effects. */
public fun <A, B, C, D, F, G, H, I, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    h: Effect<H, E>,
    i: Effect<I, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G, H, I) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c, d, f, g, h, i), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I) }

/** Like the two-effect [all] with [combine], for nine effects. */
public fun <A, B, C, D, F, G, H, I, J, R, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    h: Effect<H, E>,
    i: Effect<I, E>,
    j: Effect<J, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G, H, I, J) -> R,
): Effect<R, E> = all(listOf<Effect<Any?, E>>(a, b, c, d, f, g, h, i, j), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I, it[8] as J) }

/**
 * Runs four effects of unlike types and combines their values with [combine]. A typed failure does not stop the
 * others. When any of them fails, the result fails with every typed error in argument order. A defect fails it at
 * once. Effect TS spells this as `all` with `mode: "validate"`. The overloads up to nine effects behave the same way.
 */
public fun <A, B, C, D, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c, d), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D) }

/** Like the four-effect [validate], for five effects. */
public fun <A, B, C, D, F, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c, d, f), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F) }

/** Like the four-effect [validate], for six effects. */
public fun <A, B, C, D, F, G, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c, d, f, g), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G) }

/** Like the four-effect [validate], for seven effects. */
public fun <A, B, C, D, F, G, H, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    h: Effect<H, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G, H) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c, d, f, g, h), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H) }

/** Like the four-effect [validate], for eight effects. */
public fun <A, B, C, D, F, G, H, I, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    h: Effect<H, E>,
    i: Effect<I, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G, H, I) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c, d, f, g, h, i), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I) }

/** Like the four-effect [validate], for nine effects. */
public fun <A, B, C, D, F, G, H, I, J, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    d: Effect<D, E>,
    f: Effect<F, E>,
    g: Effect<G, E>,
    h: Effect<H, E>,
    i: Effect<I, E>,
    j: Effect<J, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C, D, F, G, H, I, J) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c, d, f, g, h, i, j), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C, it[3] as D, it[4] as F, it[5] as G, it[6] as H, it[7] as I, it[8] as J) }
