package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map

/**
 * A check of a subject [T] that passes or reports an [E]. A rule is a value: it can be named, stored in a list,
 * narrowed to part of a larger subject with [on], switched off for some subjects with [whenever] and combined with
 * [allOf], [anyOf] and [firstOf].
 *
 * ```kotlin
 * val withinLimit = Rule.of<Order, OrderError>({ it.total <= it.limit }) { OrderError.OverLimit(it.limit) }
 * val deliverable = Rule.of<Order, OrderError>({ it.address.isComplete }) { OrderError.NoAddress }
 *
 * val accepted: Result<Order, NonEmptyList<OrderError>> = order.satisfying(allOf(withinLimit, deliverable))
 * ```
 */
public fun interface Rule<in T, out E> {
    /** Passes with [Success], or reports why [subject] breaks the rule. */
    public fun check(subject: T): Result<Unit, E>

    /** Builds rules. */
    public companion object {
        /** A rule that passes when [holds] is true for the subject and otherwise reports [otherwise]. */
        public fun <T, E> of(holds: (T) -> Boolean, otherwise: (T) -> E): Rule<T, E> =
            Rule { subject -> if (holds(subject)) Success(Unit) else Failure(otherwise(subject)) }
    }
}

/** Applies this rule to the part of a larger subject that [select] picks. */
public fun <T, U, E> Rule<T, E>.on(select: (U) -> T): Rule<U, E> = Rule { subject -> check(select(subject)) }

/** Applies this rule only to the subjects for which [applies] is true. Every other subject passes. */
public fun <T, E> Rule<T, E>.whenever(applies: (T) -> Boolean): Rule<T, E> =
    Rule { subject -> if (applies(subject)) check(subject) else Success(Unit) }

/** A rule that passes when every one of [rules] passes, and otherwise reports every violation in the order given. */
public fun <T, E> allOf(vararg rules: Rule<T, E>): Rule<T, NonEmptyList<E>> =
    Rule { subject -> validate(rules.asList()) { it.check(subject) }.map { } }

/** A rule that passes when every one of [rules] passes, and otherwise reports the first violation only. */
public fun <T, E> firstOf(vararg rules: Rule<T, E>): Rule<T, E> = Rule { subject ->
    rules.asSequence().map { it.check(subject) }.firstOrNull { it is Failure } ?: Success(Unit)
}

/**
 * A rule that passes when at least one of [rules] passes, and otherwise reports the violation of each. With no
 * rules it passes.
 */
public fun <T, E> anyOf(vararg rules: Rule<T, E>): Rule<T, List<E>> = Rule { subject ->
    val outcomes = rules.map { it.check(subject) }
    if (outcomes.isEmpty() || outcomes.any { it is Success }) Success(Unit)
    else Failure(outcomes.filterIsInstance<Failure<E>>().map { it.reason })
}

/** Returns this subject when it passes [rule], or the rule's report. */
public fun <T, E> T.satisfying(rule: Rule<T, E>): Result<T, E> = rule.check(this).map { this }
