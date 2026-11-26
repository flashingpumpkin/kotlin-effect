package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success

/**
 * Why an effect failed. A cause is a non-empty list of [reasons]. Each is a typed error ([Fail]), a defect ([Die]) or
 * an interruption ([Interrupt]). Concurrent operators and finalizers combine causes, so one cause can hold several
 * reasons. Typed recovery such as [catch] sees only the first typed error, and only when the cause holds no defect.
 *
 * @property reasons Every reason the effect failed for, in the order they were recorded.
 */
public class Cause<out E> internal constructor(public val reasons: NonEmptyList<Reason<E>>) {
    /** One reason in a [Cause]. */
    public sealed interface Reason<out E>

    /**
     * A typed error, [error].
     *
     * @property error The typed error.
     */
    public data class Fail<out E>(val error: E) : Reason<E>

    /**
     * A defect, the unexpected throwable [defect].
     *
     * @property defect The throwable that was not expected.
     */
    public data class Die(val defect: Throwable) : Reason<Nothing>

    /**
     * An interruption requested by the fiber [by].
     *
     * @property by The fiber that asked for the interruption.
     */
    public data class Interrupt(val by: FiberId) : Reason<Nothing>

    /** Every typed error in the cause, in order. */
    public val failures: List<E> get() = reasons.filterIsInstance<Fail<E>>().map { it.error }

    /** Every defect in the cause, in order. */
    public val defects: List<Throwable> get() = reasons.filterIsInstance<Die>().map { it.defect }

    /** The fibers that interrupted, in order. */
    public val interruptors: List<FiberId> get() = reasons.filterIsInstance<Interrupt>().map { it.by }

    /** True when the cause holds a typed error. */
    public fun hasFails(): Boolean = reasons.any { it is Fail }

    /** True when the cause holds a defect. */
    public fun hasDies(): Boolean = reasons.any { it is Die }

    /** True when the cause holds an interruption. */
    public fun hasInterrupts(): Boolean = reasons.any { it is Interrupt }

    /** True when every reason in the cause is an interruption. */
    public fun hasInterruptsOnly(): Boolean = reasons.all { it is Interrupt }

    /** Transforms every typed error with [f]. Defects and interruptions stay as they are. */
    public fun <E2> map(f: (E) -> E2): Cause<E2> = Cause(
        NonEmptyList(mapReason(reasons.head, f), reasons.tail.map { mapReason(it, f) }),
    )

    /**
     * Returns the first typed error when the cause holds no defect. Otherwise returns the cause as a `Failure`, with
     * every typed error turned into a defect. A typed error that is a [Throwable] becomes that defect. Any other
     * becomes an [IllegalStateException] that names it. A cause of interruptions only comes back unchanged.
     */
    public fun findError(): Result<E, Cause<Nothing>> {
        val firstFailure = reasons.filterIsInstance<Fail<E>>().take(1)
        return if (hasDies() || firstFailure.isEmpty()) Failure(map(::errorAsDefect).withErrorsAsDefects()) else Success(firstFailure.first().error)
    }

    private fun withErrorsAsDefects(): Cause<Nothing> = Cause(
        NonEmptyList(defectFrom(reasons.head), reasons.tail.map(::defectFrom)),
    )

    private fun defectFrom(reason: Reason<Any?>): Reason<Nothing> = when (reason) {
        is Fail -> Die(reason.error as Throwable)
        is Die -> reason
        is Interrupt -> reason
    }

    private fun errorAsDefect(error: E): Throwable =
        if (error is Throwable) error else IllegalStateException("Typed error alongside a defect: $error")

    /** Renders the cause with one entry per reason. A defect is shown with its stack trace. */
    public fun pretty(): String = reasons.joinToString(separator = "\n") { reason ->
        when (reason) {
            is Fail -> "Fail: ${reason.error}"
            is Die -> "Die: ${reason.defect.stackTraceToString().trimEnd()}"
            is Interrupt -> "Interrupt: by fiber ${reason.by}"
        }
    }

    /** Two causes are equal when they hold the same reasons in the same order. */
    override fun equals(other: Any?): Boolean = other is Cause<*> && other.reasons == reasons

    /** A hash of the reasons. */
    override fun hashCode(): Int = reasons.hashCode()

    /** The reasons, for logs and assertions. */
    override fun toString(): String = "Cause($reasons)"

    private fun <E2> mapReason(reason: Reason<E>, f: (E) -> E2): Reason<E2> = when (reason) {
        is Fail -> Fail(f(reason.error))
        is Die -> reason
        is Interrupt -> reason
    }

    /** Builds causes of a single reason. */
    public companion object {
        /** A cause of the single typed error [error]. */
        public fun <E> fail(error: E): Cause<E> = Cause(NonEmptyList(Fail(error), emptyList()))

        /** A cause of the single defect [defect]. */
        public fun die(defect: Throwable): Cause<Nothing> = Cause(NonEmptyList(Die(defect), emptyList()))

        /** A cause of a single interruption by the fiber [by]. */
        public fun interrupt(by: FiberId): Cause<Nothing> = Cause(NonEmptyList(Interrupt(by), emptyList()))
    }
}

/** Joins two causes. The result holds the reasons of this cause and then those of [that], in order. */
public fun <E> Cause<E>.combine(that: Cause<E>): Cause<E> =
    Cause(NonEmptyList(reasons.head, reasons.tail + that.reasons))

/** How an effect ended. It is a [Success] with the value or a [Failure] with the whole [Cause]. */
public sealed interface Exit<out A, out E> {
    /**
     * The effect succeeded with [value].
     *
     * @property value The value the effect produced.
     */
    public data class Success<out A>(val value: A) : Exit<A, Nothing>

    /**
     * The effect failed for the reasons in [cause].
     *
     * @property cause Why the effect failed.
     */
    public data class Failure<out E>(val cause: Cause<E>) : Exit<Nothing, E>

    /** Builds exits. */
    public companion object {
        /** A success with [value]. */
        public fun <A> success(value: A): Exit<A, Nothing> = Success(value)

        /** A failure with the typed error [error]. */
        public fun <E> fail(error: E): Exit<Nothing, E> = Failure(Cause.fail(error))

        /** A failure with the defect [defect]. */
        public fun die(defect: Throwable): Exit<Nothing, Nothing> = Failure(Cause.die(defect))

        /** A failure with an interruption by the fiber [by]. */
        public fun interrupt(by: FiberId): Exit<Nothing, Nothing> = Failure(Cause.interrupt(by))

        /** A failure with [cause]. */
        public fun <E> failCause(cause: Cause<E>): Exit<Nothing, E> = Failure(cause)
    }
}

/** Turns a success into `Success` and a failure into a `Failure` that holds its whole cause. */
public fun <A, E> Exit<A, E>.toResult(): Result<A, Cause<E>> = when (this) {
    is Exit.Success -> Success(value)
    is Exit.Failure -> Failure(cause)
}

/**
 * The exception [EffectRuntime.runSync] throws for a defect or an interruption. [failure] holds the whole cause. The
 * message is [Cause.pretty], and the exception's cause is the first defect, when there is one.
 *
 * @property failure The cause the fiber ended with.
 */
public class FiberFailure(public val failure: Cause<Any?>) : RuntimeException(failure.pretty(), failure.defects.firstOrNull())
