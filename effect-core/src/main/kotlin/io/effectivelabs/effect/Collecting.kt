@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Runs [f] for each item and collects the values in input order. Sequentially, it stops at the first failure and does
 * not run later items. Concurrently, each item runs on a child fiber, with at most `permits` at once under
 * [Concurrency.bounded]. The first failure interrupts the other branches. The operator returns only after every
 * branch has ended and run its cleanup. It fails with the real failure and leaves out the interruptions of the
 * siblings.
 *
 * ```kotlin
 * val reservations: Effect<List<Reservation>, CheckoutError> =
 *     Effect.forEach(lines, Concurrency.bounded(4)) { inventory.reserve(it) }
 * ```
 */
public fun <T, A, E> Effect.Companion.forEach(
    items: Iterable<T>,
    concurrency: Concurrency = Concurrency.Sequential,
    f: (T) -> Effect<A, E>,
): Effect<List<A>, E> = Defer {
    val inputs = items.toList()
    when (concurrency) {
        Concurrency.Sequential -> forEachSequential(inputs, f)
        Concurrency.Unbounded -> forEachConcurrent(inputs, inputs.size, f)
        is Concurrency.Bounded -> forEachConcurrent(inputs, minOf(concurrency.permits, inputs.size), f)
    }
}

/** Like [forEach], and discards the values. Effect TS spells this as `forEach` with the `discard` option. */
public fun <T, E> Effect.Companion.forEachDiscard(
    items: Iterable<T>,
    concurrency: Concurrency = Concurrency.Sequential,
    f: (T) -> Effect<Any?, E>,
): Effect<Unit, E> = forEach(items, concurrency, f).asUnit()

/**
 * Runs every effect and collects the values in input order. It fails fast as [forEach] does. Under a concurrency
 * other than [Concurrency.Sequential], the first failure interrupts the rest and the operator waits for their
 * cleanup.
 *
 * ```kotlin
 * val prices: Effect<List<Price>, CatalogueError> =
 *     Effect.all(skus.map { catalogue.price(it) }, Concurrency.Unbounded)
 * ```
 */
public fun <A, E> Effect.Companion.all(
    effects: Iterable<Effect<A, E>>,
    concurrency: Concurrency = Concurrency.Sequential,
): Effect<List<A>, E> = forEach(effects, concurrency) { it }

/**
 * Runs two effects and pairs their values. It fails fast as [forEach] does.
 *
 * ```kotlin
 * val both: Effect<Pair<Customer, Cart>, CheckoutError> =
 *     Effect.all(customers.find(id), carts.find(id), concurrency = Concurrency.Unbounded)
 * ```
 */
public fun <A, B, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    concurrency: Concurrency = Concurrency.Sequential,
): Effect<Pair<A, B>, E> = all(listOf<Effect<Any?, E>>(a, b), concurrency).map { Pair(it[0] as A, it[1] as B) }

/** Runs three effects and gives their values as a [Triple]. It fails fast as [forEach] does. */
public fun <A, B, C, E> Effect.Companion.all(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    concurrency: Concurrency = Concurrency.Sequential,
): Effect<Triple<A, B, C>, E> =
    all(listOf<Effect<Any?, E>>(a, b, c), concurrency).map { Triple(it[0] as A, it[1] as B, it[2] as C) }

/** Runs every effect and keeps the successes in input order. Typed failures are dropped. A defect still fails it. */
public fun <A, E> Effect.Companion.allSuccesses(
    effects: Iterable<Effect<A, E>>,
    concurrency: Concurrency = Concurrency.Sequential,
): Effect<List<A>, Nothing> = partition(effects, concurrency) { it }.map { it.successes }

/**
 * Runs [f] for every item and splits the outcomes into successes and typed errors, each in input order. A typed
 * failure never stops the other items, so the result never fails with a typed error. A defect is not collected. It
 * fails the operator and interrupts the other branches.
 */
public fun <T, A, E> Effect.Companion.partition(
    items: Iterable<T>,
    concurrency: Concurrency = Concurrency.Sequential,
    f: (T) -> Effect<A, E>,
): Effect<Partitioned<A, E>, Nothing> = forEach(items, concurrency) { f(it).result() }.map { results ->
    Partitioned(
        results.filterIsInstance<Success<A>>().map { it.value },
        results.filterIsInstance<Failure<E>>().map { it.reason },
    )
}

/**
 * Runs [f] for every item and succeeds with every value, or fails with every typed error in input order. Unlike
 * [forEach], a typed failure does not stop the other items. A defect fails it at once, as in [partition]. Effect TS 3
 * calls this `validateAll`.
 */
public fun <T, A, E> Effect.Companion.validate(
    items: Iterable<T>,
    concurrency: Concurrency = Concurrency.Sequential,
    f: (T) -> Effect<A, E>,
): Effect<List<A>, NonEmptyList<E>> = partition(items, concurrency, f).flatMap { partitioned ->
    when (val failures = NonEmptyList.from(partitioned.failures)) {
        is Success -> Fail(Cause.fail(failures.value))
        is Failure -> Succeed(partitioned.successes)
    }
}

/**
 * Runs two effects of unlike types and combines their values with [combine]. When any of them fails, the result fails
 * with every typed error in argument order. Effect TS spells this as `all` with `mode: "validate"`.
 */
public fun <A, B, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b), concurrency).map { combine(it[0] as A, it[1] as B) }

/** Like the two-effect [validate], for three effects. */
public fun <A, B, C, R, E> Effect.Companion.validate(
    a: Effect<A, E>,
    b: Effect<B, E>,
    c: Effect<C, E>,
    concurrency: Concurrency = Concurrency.Sequential,
    combine: (A, B, C) -> R,
): Effect<R, NonEmptyList<E>> = validateAll(listOf<Effect<Any?, E>>(a, b, c), concurrency).map { combine(it[0] as A, it[1] as B, it[2] as C) }

/** Folds the items from left to right with the effectful [f], starting from [initial]. It stops at the first failure. */
public fun <T, S, E> Effect.Companion.reduce(items: Iterable<T>, initial: S, f: (S, T) -> Effect<S, E>): Effect<S, E> = Defer {
    reduceFrom(items.iterator(), initial, f)
}

/**
 * Keeps the items whose effectful [predicate] succeeds with true, in input order. A failing predicate fails the
 * operator, as in [forEach].
 */
public fun <T, E> Effect.Companion.filter(
    items: Iterable<T>,
    concurrency: Concurrency = Concurrency.Sequential,
    predicate: (T) -> Effect<Boolean, E>,
): Effect<List<T>, E> = forEach(items, concurrency) { item -> predicate(item).map { keep -> item to keep } }
    .map { decided -> decided.filter { it.second }.map { it.first } }

/**
 * Succeeds with true when [predicate] holds for some item. It checks the items one after another and stops at the
 * first match. It is false for no items.
 */
public fun <T, E> Effect.Companion.exists(items: Iterable<T>, predicate: (T) -> Effect<Boolean, E>): Effect<Boolean, E> =
    findFirst(items, predicate).map { it is Success }

/**
 * Succeeds with true when [predicate] holds for every item. It checks the items one after another and stops at the
 * first item that does not match. It is true for no items.
 */
public fun <T, E> Effect.Companion.every(items: Iterable<T>, predicate: (T) -> Effect<Boolean, E>): Effect<Boolean, E> =
    findFirst(items) { item -> predicate(item).map { !it } }.map { it is Failure }

/** The reason [findFirst] gives when no item matched. */
public data object NoneMatched

/**
 * Checks the items one after another and succeeds with the first one that matches [predicate]. When none matches, it
 * succeeds with a `Failure` of [NoneMatched]. A failing predicate stops the search and fails the operator.
 */
public fun <T, E> Effect.Companion.findFirst(
    items: Iterable<T>,
    predicate: (T) -> Effect<Boolean, E>,
): Effect<Result<T, NoneMatched>, E> = Defer { findFrom(items.iterator(), predicate) }

/**
 * Runs [body] on the state while [continueWhile] holds and succeeds with the final state. When [continueWhile] is
 * false at once, it returns [initial] and runs nothing. It stops at the first failure.
 */
public fun <S, E> Effect.Companion.iterate(initial: S, continueWhile: (S) -> Boolean, body: (S) -> Effect<S, E>): Effect<S, E> =
    Defer { if (continueWhile(initial)) body(initial).flatMap { iterate(it, continueWhile, body) } else Succeed(initial) }

/**
 * Runs [body] for each state from [initial], advanced by [step], while [continueWhile] holds. It collects the values
 * of [body] in order and stops at the first failure.
 */
public fun <S, A, E> Effect.Companion.loop(
    initial: S,
    continueWhile: (S) -> Boolean,
    step: (S) -> S,
    body: (S) -> Effect<A, E>,
): Effect<List<A>, E> = Defer { loopFrom(initial, continueWhile, step, body, ArrayList()) }

private fun <S, A, E> loopFrom(
    state: S,
    continueWhile: (S) -> Boolean,
    step: (S) -> S,
    body: (S) -> Effect<A, E>,
    collected: ArrayList<A>,
): Effect<List<A>, E> = Defer {
    if (continueWhile(state)) {
        body(state).flatMap { value ->
            collected.add(value)
            loopFrom(step(state), continueWhile, step, body, collected)
        }
    } else {
        Succeed(collected.toList())
    }
}

private fun <T, S, E> reduceFrom(remaining: Iterator<T>, accumulated: S, f: (S, T) -> Effect<S, E>): Effect<S, E> = Defer {
    if (remaining.hasNext()) f(accumulated, remaining.next()).flatMap { reduceFrom(remaining, it, f) } else Succeed(accumulated)
}

private fun <T, E> findFrom(remaining: Iterator<T>, predicate: (T) -> Effect<Boolean, E>): Effect<Result<T, NoneMatched>, E> = Defer {
    if (remaining.hasNext()) {
        val candidate = remaining.next()
        predicate(candidate).flatMap { matched -> if (matched) Succeed(Success(candidate)) else findFrom(remaining, predicate) }
    } else {
        Succeed(Failure(NoneMatched))
    }
}

internal fun <E> validateAll(effects: List<Effect<Any?, E>>, concurrency: Concurrency): Effect<List<Any?>, NonEmptyList<E>> =
    Effect.validate(effects, concurrency) { it }

internal fun <T, A, E> forEachSequential(items: List<T>, f: (T) -> Effect<A, E>): Effect<List<A>, E> = Defer {
    collectFrom(items.iterator(), f, ArrayList(items.size))
}

private fun <T, A, E> collectFrom(remaining: Iterator<T>, f: (T) -> Effect<A, E>, collected: ArrayList<A>): Effect<List<A>, E> = Defer {
    if (remaining.hasNext()) {
        f(remaining.next()).flatMap { value ->
            collected.add(value)
            collectFrom(remaining, f, collected)
        }
    } else {
        Succeed(collected.toList())
    }
}

private fun <T, A, E> forEachConcurrent(items: List<T>, workerCount: Int, f: (T) -> Effect<A, E>): Effect<List<A>, E> {
    if (items.isEmpty()) return Succeed(emptyList())
    val results = AtomicReferenceArray<Any?>(items.size)
    val nextIndex = AtomicInteger(0)
    val stopped = AtomicBoolean(false)

    fun work(): Effect<Unit, E> = Defer {
        val index = nextIndex.getAndIncrement()
        if (index >= items.size || stopped.get()) {
            Effect.unit
        } else {
            f(items[index]).flatMap { value ->
                results.set(index, value)
                work()
            }
        }
    }

    return supervise(List(workerCount) { work() }, stopped) { exits ->
        val failures = exits.filterIsInstance<Exit.Failure<E>>().map { it.cause }
        if (failures.isEmpty()) Succeed(List(items.size) { results.get(it) as A }) else Fail(mostRelevant(failures))
    }
}

internal fun <A, E, B> supervise(
    branches: List<Effect<A, E>>,
    stopped: AtomicBoolean,
    stopOn: (Exit<A, E>) -> Boolean = { it is Exit.Failure },
    decide: (List<Exit<A, E>>) -> Effect<B, E>,
): Effect<B, E> = Effect.uninterruptibleMask { restore ->
    WithFiber { parent ->
        val siblings = AtomicReference<List<FiberRuntime>>(emptyList())

        fun stopOthers(self: FiberRuntime) {
            stopped.set(true)
            siblings.get().filter { it !== self }.forEach { it.requestInterrupt(self.id) }
        }

        val workers = branches.map { branch ->
            parent.fork(
                WithFiber { self ->
                    Effect.uninterruptibleMask { restoreBranch ->
                        Fold(
                            restoreBranch(branch),
                            { cause -> Sync { if (stopOn(Exit.Failure(cause))) stopOthers(self) }.andThen(Fail(cause)) },
                            { value -> Sync { if (stopOn(Exit.Success(value))) stopOthers(self) }.map { value } },
                        )
                    }
                },
                ForkKind.Child,
            )
        }
        siblings.set(workers)
        if (stopped.get()) workers.forEach { it.requestInterrupt(parent.id) }

        val awaitAll = forEachSequential(workers) { it.await() }
        Fold(
            restore(awaitAll),
            { cause ->
                forEachSequential(workers) { it.interruptFork() }.andThen(awaitAll).andThen(Fail(cause))
            },
            { exits -> restore(decide(exits as List<Exit<A, E>>)) },
        )
    }
}

internal fun <E> mostRelevant(failures: List<Cause<E>>): Cause<E> {
    val combined = failures.reduce { all, next -> all.combine(next) }
    val real = combined.reasons.filter { it !is Cause.Interrupt }
    return if (real.isEmpty()) combined else Cause(NonEmptyList(real.first(), real.drop(1)))
}
