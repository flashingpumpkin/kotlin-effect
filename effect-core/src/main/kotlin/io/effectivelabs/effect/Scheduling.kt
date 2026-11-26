package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success

private fun <In, Out> Schedule<In, Out>.decide(state: Any?, input: In): Effect<Decision<Out>, Nothing> =
    WithFiber { fiber -> Sync { step(state, input, ScheduleTick(fiber.runtime.clock.instant(), fiber.runtime.random)) } }

/**
 * Runs this effect again after a typed failure, as long as [schedule] continues. Each typed error is the schedule's
 * input, and the fiber sleeps the schedule's delay before the next attempt. When the schedule stops, it fails with the
 * last error. A defect or an interruption is never retried. `Schedule.recurs(n)` allows n retries, so the effect runs
 * at most n + 1 times.
 *
 * ```kotlin
 * val backoff = Schedule.exponential(200.milliseconds).jittered() and Schedule.recurs(3)
 * val charged: Effect<Charge, ProviderError> = provider.charge(order).retry(backoff)
 * ```
 */
public fun <A, E> Effect<A, E>.retry(schedule: Schedule<E, *>): Effect<A, E> =
    retryFrom(this, schedule, schedule.initial) { cause, _, _ -> Fail(cause) }

/**
 * Like [retry], and stops at the first typed error that does not match [predicate], failing with it. With no
 * schedule, it retries at once without limit. Effect TS spells this as `retry` with the `while` option.
 */
public fun <A, E> Effect<A, E>.retryWhile(schedule: Schedule<E, *> = Schedule.forever, predicate: (E) -> Boolean): Effect<A, E> =
    retry(schedule.whileInput(predicate))

/**
 * Like [retry], and stops at the first typed error that matches [predicate], failing with it. With no schedule, it
 * retries at once without limit. Effect TS spells this as `retry` with the `until` option.
 */
public fun <A, E> Effect<A, E>.retryUntil(schedule: Schedule<E, *> = Schedule.forever, predicate: (E) -> Boolean): Effect<A, E> =
    retry(schedule.untilInput(predicate))

/**
 * Like [retry], and when the schedule stops, continues with [orElse] instead of failing. [orElse] receives the last
 * typed error and the schedule's last output, and may fail with another error type.
 */
public fun <A, E, Out, E2> Effect<A, E>.retryOrElse(schedule: Schedule<E, Out>, orElse: (E, Out) -> Effect<A, E2>): Effect<A, E2> =
    retryFrom(this, schedule, schedule.initial) { _, error, output -> orElse(error, output) }

private fun <A, E, Out, E2> retryFrom(
    effect: Effect<A, E>,
    schedule: Schedule<E, Out>,
    state: Any?,
    orElse: (Cause<E>, E, Out) -> Effect<A, E2>,
): Effect<A, E2> = Fold(
    effect,
    { cause ->
        when (val error = cause.findError()) {
            is Failure -> Fail(error.reason)
            is Success -> schedule.decide(state, error.value).flatMap { decision ->
                when (decision) {
                    is Decision.Continue -> Effect.sleep(decision.delay).andThen(retryFrom(effect, schedule, decision.state, orElse))
                    is Decision.Done -> orElse(cause, error.value, decision.output)
                }
            }
        }
    },
    { Succeed(it) },
)

/**
 * Runs this effect, then repeats it as long as [schedule] continues, sleeping the schedule's delay after each run
 * ends. Each success value is the schedule's input. It succeeds with the schedule's last output, not the effect's
 * value. It stops at the first failure and fails with it. `Schedule.recurs(n)` allows n repetitions, so n + 1 runs.
 *
 * ```kotlin
 * val pings: Effect<Pair<Int, Int>, ProviderError> =
 *     provider.ping().repeat(Schedule.spaced(2.seconds) and Schedule.recurs(4))
 * ```
 */
public fun <A, E, Out> Effect<A, E>.repeat(schedule: Schedule<A, Out>): Effect<Out, E> = repeatFrom(this, schedule, schedule.initial)

private fun <A, E, Out> repeatFrom(effect: Effect<A, E>, schedule: Schedule<A, Out>, state: Any?): Effect<Out, E> =
    effect.flatMap { value ->
        schedule.decide(state, value).flatMap { decision ->
            when (decision) {
                is Decision.Continue -> Effect.sleep(decision.delay).andThen(repeatFrom(effect, schedule, decision.state))
                is Decision.Done -> Succeed(decision.output)
            }
        }
    }

/**
 * Repeats this effect while its value matches [predicate] and succeeds with the last value. With no schedule, it
 * repeats at once. With a schedule, it also stops when the schedule stops. Effect TS spells this as `repeat` with
 * the `while` option.
 */
public fun <A, E> Effect<A, E>.repeatWhile(schedule: Schedule<A, *> = Schedule.forever, predicate: (A) -> Boolean): Effect<A, E> =
    repeat(schedule.whileInput(predicate).passthrough())

/**
 * Repeats this effect until its value matches [predicate] and succeeds with the last value. With no schedule, it
 * repeats at once. With a schedule, it also stops when the schedule stops. Effect TS spells this as `repeat` with
 * the `until` option.
 */
public fun <A, E> Effect<A, E>.repeatUntil(schedule: Schedule<A, *> = Schedule.forever, predicate: (A) -> Boolean): Effect<A, E> =
    repeat(schedule.untilInput(predicate).passthrough())

/** Like [repeat], and recovers from a typed failure during the repetition with [orElse]. */
public fun <A, E, Out, E2> Effect<A, E>.repeatOrElse(schedule: Schedule<A, Out>, orElse: (E) -> Effect<Out, E2>): Effect<Out, E2> =
    repeat(schedule).catch(orElse)

/** Runs this effect again at once after every typed failure until it succeeds. A defect or an interruption is not retried. */
public fun <A, E> Effect<A, E>.eventually(): Effect<A, Nothing> = Fold(
    this,
    { cause ->
        when (val error = cause.findError()) {
            is Failure -> Fail(error.reason)
            is Success -> Effect.yieldNow.andThen(eventually())
        }
    },
    { Succeed(it) },
)
