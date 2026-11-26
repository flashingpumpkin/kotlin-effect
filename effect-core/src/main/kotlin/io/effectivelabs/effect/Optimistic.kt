package io.effectivelabs.effect

import dev.forkhandles.result4k.Result
import kotlin.time.Duration.Companion.milliseconds

private val contention: Schedule<Any?, *> = Schedule.exponential(5.milliseconds).jittered() and Schedule.recurs(5)

/**
 * Changes stored state under optimistic concurrency. It runs [read], gives the state to [decide], and gives the
 * state and the decision to [write]. When any of them fails with an error that [stale] accepts, all three run again
 * from [read], after the delay [schedule] gives. Any other error fails the effect at once. When [schedule] ends,
 * the effect fails with the last stale error.
 *
 * [decide] is a pure function because it may run several times. [write] must refuse to write over a state newer
 * than the one it was given, by a version column, a conditional update or a unique index, and report that refusal
 * as an error that [stale] accepts. Nothing outside the three steps is repeated.
 *
 * The default [schedule] retries five times with a jittered delay that starts at five milliseconds and doubles.
 *
 * ```kotlin
 * fun withdraw(id: AccountId, amount: Money): Effect<Account, AccountError> =
 *     Effect.optimistic(
 *         read = accounts.find(id),
 *         decide = { account -> account.withdraw(amount) },
 *         write = { _, withdrawn -> accounts.save(withdrawn) },
 *     ) { it is AccountError.Stale }
 * ```
 */
public fun <S, D, A, E> Effect.Companion.optimistic(
    read: Effect<S, E>,
    decide: (S) -> Result<D, E>,
    write: (S, D) -> Effect<A, E>,
    schedule: Schedule<E, *> = contention,
    stale: (E) -> Boolean,
): Effect<A, E> =
    read.flatMap { state -> Effect.fromResult(decide(state)).flatMap { decision -> write(state, decision) } }
        .retryWhile(schedule, stale)
