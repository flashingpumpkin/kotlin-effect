package io.effectivelabs.effect

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** What a [CircuitStore] answers when a call asks to go through. */
public sealed interface Admission {
    /** The circuit is closed. The call goes through. */
    public data object Allowed : Admission

    /** The circuit was open long enough. This one call goes through to test the dependency. */
    public data object Trial : Admission

    /**
     * The circuit is open, or a trial is under way. Ask again at [until].
     *
     * @property until When to ask again.
     */
    public data class Refused(val until: Instant) : Admission
}

/**
 * Where a [CircuitBreaker] keeps the state of its circuits. [InMemoryCircuitStore] keeps it in the process.
 * Implement it on a shared store so that several processes open and close a circuit together.
 */
public interface CircuitStore {
    /**
     * Decides whether a call for [key] may go through at [now]. A circuit that has been open for [openFor] admits
     * one trial and refuses the rest until that trial is recorded or [openFor] has passed again.
     */
    public fun admit(key: String, now: Instant, openFor: Duration): Effect<Admission, Nothing>

    /**
     * Records the outcome of a call that was admitted. A success closes the circuit and clears its count. A failure
     * of a trial opens it again for [openFor]. Any other failure adds one to the count, and the circuit opens for
     * [openFor] when the count reaches [threshold].
     */
    public fun record(key: String, now: Instant, succeeded: Boolean, threshold: Int, openFor: Duration): Effect<Unit, Nothing>
}

/** A [CircuitStore] that keeps its circuits in the process. */
public class InMemoryCircuitStore : CircuitStore {
    private sealed interface Circuit {
        class Closed(val failures: Int) : Circuit

        class Open(val until: Instant) : Circuit

        class Trying(val until: Instant) : Circuit
    }

    private val circuits = ConcurrentHashMap<String, Circuit>()

    override fun admit(key: String, now: Instant, openFor: Duration): Effect<Admission, Nothing> = Effect.sync {
        var admission: Admission = Admission.Allowed
        circuits.compute(key) { _, circuit ->
            when (circuit) {
                null, is Circuit.Closed -> circuit
                is Circuit.Open -> if (now.isBefore(circuit.until)) circuit.also { admission = Admission.Refused(circuit.until) } else trial(now, openFor).also { admission = Admission.Trial }
                is Circuit.Trying -> if (now.isBefore(circuit.until)) circuit.also { admission = Admission.Refused(circuit.until) } else trial(now, openFor).also { admission = Admission.Trial }
            }
        }
        admission
    }

    override fun record(key: String, now: Instant, succeeded: Boolean, threshold: Int, openFor: Duration): Effect<Unit, Nothing> = Effect.sync {
        circuits.compute(key) { _, circuit ->
            val until = now.plus(openFor.toJavaDuration())
            when {
                succeeded -> null
                circuit is Circuit.Trying -> Circuit.Open(until)
                circuit is Circuit.Open -> circuit
                else -> ((circuit as? Circuit.Closed)?.failures ?: 0).let { failures -> if (failures + 1 >= threshold) Circuit.Open(until) else Circuit.Closed(failures + 1) }
            }
        }
    }.asUnit()

    private fun trial(now: Instant, openFor: Duration): Circuit = Circuit.Trying(now.plus(openFor.toJavaDuration()))
}

/**
 * Stops calling a dependency that keeps failing, per key. After [failureThreshold] failures in a row the circuit for
 * that key opens, and calls fail at once for [openFor] without reaching the dependency. Then one call is let through
 * as a trial. Its success closes the circuit and its failure opens it again.
 *
 * ```kotlin
 * val breaker = CircuitBreaker(failureThreshold = 5, openFor = 30.seconds)
 *
 * fun charge(order: Order): Effect<Charge, PaymentError> =
 *     breaker.protect("payments", provider.charge(order), refused = { PaymentError.Unavailable }) { it is PaymentError.Unavailable }
 * ```
 */
public class CircuitBreaker(
    private val failureThreshold: Int = 5,
    private val openFor: Duration = 30.seconds,
    private val store: CircuitStore = InMemoryCircuitStore(),
) {
    init {
        require(failureThreshold >= 1 && openFor > Duration.ZERO) { "A circuit breaker needs a positive threshold and open time" }
    }

    /**
     * Runs [effect] when the circuit of [key] lets it through, and otherwise fails with [refused] of the instant to
     * try again. A defect counts as a failure of the dependency. A typed error counts only when [counts] accepts it,
     * so an answer such as "card declined" leaves the circuit closed. An interruption counts as nothing.
     */
    public fun <A, E> protect(key: String, effect: Effect<A, E>, refused: (Instant) -> E, counts: (E) -> Boolean = { true }): Effect<A, E> =
        Effect.now().flatMap { now -> store.admit(key, now, openFor) }.flatMap { admission ->
            when (admission) {
                is Admission.Refused -> Effect.fail(refused(admission.until))
                Admission.Allowed, Admission.Trial -> effect.onExit { exit -> record(key, exit, counts) }
            }
        }

    private fun <A, E> record(key: String, exit: Exit<A, E>, counts: (E) -> Boolean): Effect<Unit, Nothing> = when {
        exit is Exit.Failure && exit.cause.hasInterruptsOnly() -> Effect.unit
        else -> Effect.now().flatMap { now ->
            val failed = exit is Exit.Failure && (exit.cause.hasDies() || exit.cause.failures.any(counts))
            store.record(key, now, !failed, failureThreshold, openFor)
        }
    }
}
