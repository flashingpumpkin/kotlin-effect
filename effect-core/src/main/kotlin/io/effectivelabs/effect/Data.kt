package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success

/**
 * A list with at least one element, [head] followed by [tail]. Effect TS calls this `NonEmptyArray`.
 *
 * @property head The first element.
 * @property tail The elements after the first.
 */
public class NonEmptyList<out T>(public val head: T, public val tail: List<T>) : AbstractList<T>() {
    /** The number of elements, which is at least one. */
    override val size: Int get() = 1 + tail.size

    /** The element at [index], counting from zero. */
    override fun get(index: Int): T = if (index == 0) head else tail[index - 1]

    /** The reason [from] gives for an empty list. */
    public data object EmptyList

    /** Builds non-empty lists. */
    public companion object {
        /** A list of [head] followed by [tail]. */
        public fun <T> of(head: T, vararg tail: T): NonEmptyList<T> = NonEmptyList(head, tail.toList())

        /** Succeeds with a non-empty list of [items], or fails with [EmptyList] when [items] is empty. */
        public fun <T> from(items: List<T>): Result<NonEmptyList<T>, EmptyList> =
            if (items.isEmpty()) Failure(EmptyList) else Success(NonEmptyList(items.first(), items.drop(1)))
    }
}

/**
 * The identity of a fiber, which interruption causes name.
 *
 * @property value The id as text, such as `#7`.
 */
@JvmInline
public value class FiberId(public val value: String) {
    /** The id as text. */
    override fun toString(): String = value
}

/**
 * How a collection operator such as [forEach] runs its effects. [Sequential] is the default. [Unbounded] and
 * [bounded] run the effects on child fibers.
 */
public sealed interface Concurrency {
    /** Runs the effects one after another on the current fiber, in order. */
    public data object Sequential : Concurrency

    /** Runs every effect at once, each on its own child fiber. */
    public data object Unbounded : Concurrency

    /**
     * Runs at most [permits] effects at once on child fibers. Build it with [Concurrency.bounded].
     *
     * @property permits How many effects may run at once.
     */
    public class Bounded internal constructor(public val permits: Int) : Concurrency {
        /** Two bounds are equal when they allow the same number of effects. */
        override fun equals(other: Any?): Boolean = other is Bounded && other.permits == permits

        /** A hash of the number of permits. */
        override fun hashCode(): Int = permits

        /** The bound, for logs and assertions. */
        override fun toString(): String = "Bounded($permits)"
    }

    /** Builds a bounded concurrency. */
    public companion object {
        /** Runs at most [permits] effects at once. A count below one throws [IllegalArgumentException]. */
        public fun bounded(permits: Int): Concurrency {
            require(permits >= 1) { "Concurrency.bounded needs at least 1 permit, got $permits" }
            return Bounded(permits)
        }
    }
}

/**
 * The outcome of [partition]. [successes] and [failures] each keep input order.
 *
 * @property successes The values of the effects that succeeded, in input order.
 * @property failures The errors of the effects that failed, in input order.
 */
public data class Partitioned<out A, out E>(val successes: List<A>, val failures: List<E>)

/** Whether a fiber is still running, as [Fiber.status] reports it. */
public sealed interface FiberStatus<out A, out E> {
    /** The fiber has not ended. */
    public data object Running : FiberStatus<Nothing, Nothing>

    /**
     * The fiber has ended with [exit].
     *
     * @property exit How the fiber ended.
     */
    public data class Done<out A, out E>(val exit: Exit<A, E>) : FiberStatus<A, E>
}

/** Marks runtime internals for `effect-test` and integrations. They carry no compatibility guarantee. */
@RequiresOptIn(message = "Runtime internals for effect-test and integrations. No compatibility guarantee.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class InternalEffectApi
