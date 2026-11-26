@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toKotlinDuration

internal class ScheduleTick(val now: Instant, val random: Random)

internal sealed interface Decision<out Out> {
    val output: Out

    class Continue<out Out>(val state: Any?, override val output: Out, val delay: Duration) : Decision<Out>

    class Done<out Out>(override val output: Out) : Decision<Out>
}

/**
 * A policy that decides whether to go on and how long to wait first. It drives both [retry] and [repeat]. At each
 * step a schedule takes an input, which is the typed error for [retry] and the success value for [repeat], and gives
 * an output, a decision to continue or stop, and a delay.
 *
 * A schedule is a pure step function over a private state. A schedule value holds no state of its own. Every run
 * starts from the initial state, so one value can be shared between fibers and runs.
 *
 * ```kotlin
 * private val backoff = Schedule.exponential(200.milliseconds).jittered() and Schedule.recurs(3)
 * ```
 */
public class Schedule<in In, out Out> internal constructor(
    internal val initial: Any?,
    internal val step: (state: Any?, input: In, tick: ScheduleTick) -> Decision<Out>,
) {
    /** Transforms every output with [f]. The decisions and delays stay the same. */
    public fun <Out2> map(f: (Out) -> Out2): Schedule<In, Out2> = Schedule(initial) { state, input, tick ->
        when (val decision = step(state, input, tick)) {
            is Decision.Continue -> Decision.Continue(decision.state, f(decision.output), decision.delay)
            is Decision.Done -> Decision.Done(f(decision.output))
        }
    }

    /** Adapts each input with [f] before the schedule sees it. */
    public fun <In2> mapInput(f: (In2) -> In): Schedule<In2, Out> = Schedule(initial) { state, input, tick -> step(state, f(input), tick) }

    /** Replaces each delay with the result of [f], which receives the output and the old delay. */
    public fun modifyDelay(f: (Out, Duration) -> Duration): Schedule<In, Out> = Schedule(initial) { state, input, tick ->
        when (val decision = step(state, input, tick)) {
            is Decision.Continue -> Decision.Continue(decision.state, decision.output, f(decision.output, decision.delay))
            is Decision.Done -> decision
        }
    }

    /** Adds the delay [f] computes from the output to each delay. */
    public fun addDelay(f: (Out) -> Duration): Schedule<In, Out> = modifyDelay { output, delay -> delay + f(output) }

    /** Replaces each delay with [f] of the old delay. */
    public fun delayed(f: (Duration) -> Duration): Schedule<In, Out> = modifyDelay { _, delay -> f(delay) }

    /**
     * Scales each delay by a random factor between 0.8 and 1.2. The factor is drawn from the runtime's [Random], so a
     * seeded runtime reproduces the delays.
     */
    public fun jittered(): Schedule<In, Out> = Schedule(initial) { state, input, tick ->
        when (val decision = step(state, input, tick)) {
            is Decision.Continue -> Decision.Continue(decision.state, decision.output, decision.delay * (0.8 + 0.4 * tick.random.nextDouble()))
            is Decision.Done -> decision
        }
    }

    /** Stops at the first output that does not match [predicate]. */
    public fun whileOutput(predicate: (Out) -> Boolean): Schedule<In, Out> = Schedule(initial) { state, input, tick ->
        val decision = step(state, input, tick)
        if (predicate(decision.output)) decision else Decision.Done(decision.output)
    }

    /** Stops at the first output that matches [predicate]. */
    public fun untilOutput(predicate: (Out) -> Boolean): Schedule<In, Out> = whileOutput { !predicate(it) }

    /** Stops once [duration] has elapsed on the runtime clock since the first step. */
    public fun upTo(duration: Duration): Schedule<In, Out> = and(during(duration)).map { it.first }

    /**
     * Collects the outputs into a list. When the schedule stops, the list holds the output of every recurrence. The
     * output of the final step, which stopped it, is not included.
     */
    public fun collectAllOutputs(): Schedule<In, List<Out>> = Schedule(initial to emptyList<Out>()) { state, input, tick ->
        val (inner, collected) = state as Pair<Any?, List<Out>>
        when (val decision = step(inner, input, tick)) {
            is Decision.Continue -> Decision.Continue(decision.state to collected + decision.output, collected, decision.delay)
            is Decision.Done -> Decision.Done(collected)
        }
    }

    /** Starts the schedule again from its initial state once [duration] has elapsed since it last started. */
    public fun resetAfter(duration: Duration): Schedule<In, Out> = Schedule(initial to emptyList<Instant>()) { state, input, tick ->
        val (inner, startedAt) = state as Pair<Any?, List<Instant>>
        val expired = startedAt.any { java.time.Duration.between(it, tick.now).toKotlinDuration() >= duration }
        val started = if (expired) listOf(tick.now) else startedAt.ifEmpty { listOf(tick.now) }
        when (val decision = step(if (expired) initial else inner, input, tick)) {
            is Decision.Continue -> Decision.Continue(decision.state to started, decision.output, decision.delay)
            is Decision.Done -> decision
        }
    }

    /** Schedule constructors. */
    public companion object {
        /** Recurs without end and without delay. Its output counts the recurrences from zero. */
        public val forever: Schedule<Any?, Int> = Schedule(0) { state, _, _ -> Decision.Continue((state as Int) + 1, state, Duration.ZERO) }

        /** Allows exactly one recurrence, so [repeat] runs the effect twice and [retry] runs it at most twice. */
        public val once: Schedule<Any?, Int> = recurs(1)

        /** Recurs without end and without delay. Its output is the time elapsed since the first step. */
        public val elapsed: Schedule<Any?, Duration> = Schedule(emptyList<Instant>()) { state, _, tick ->
            val started = (state as List<Instant>).ifEmpty { listOf(tick.now) }
            Decision.Continue(started, java.time.Duration.between(started.first(), tick.now).toKotlinDuration(), Duration.ZERO)
        }

        /**
         * Allows [times] recurrences without delay. [repeat] therefore runs the effect `times + 1` times, and [retry]
         * retries at most [times] times. Its output counts the recurrences from zero. A negative count throws
         * [IllegalArgumentException] when the schedule is built.
         */
        public fun recurs(times: Int): Schedule<Any?, Int> {
            require(times >= 0) { "Schedule.recurs needs a non-negative count, got $times" }
            return Schedule(0) { state, _, _ ->
                val count = state as Int
                if (count < times) Decision.Continue(count + 1, count, Duration.ZERO) else Decision.Done(count)
            }
        }

        /**
         * Recurs without end and waits [interval] after each run ends. Its output counts the recurrences from zero.
         */
        public fun spaced(interval: Duration): Schedule<Any?, Int> =
            Schedule(0) { state, _, _ -> Decision.Continue((state as Int) + 1, state, interval) }

        /**
         * Recurs without end on a wall-clock cadence of [interval], so the time a run takes is subtracted from the
         * wait. After a run overruns the interval, the next run starts at once, and missed slots are not replayed.
         * Its output counts the recurrences from zero.
         */
        public fun fixed(interval: Duration): Schedule<Any?, Int> = Schedule(FixedState(emptyList(), 0)) { state, _, tick ->
            val fixed = state as FixedState
            val now = tick.now.toEpochMilli()
            val intervalMillis = interval.inWholeMilliseconds
            val delayMillis = fixed.anchor.map { anchor ->
                if (intervalMillis == 0L || now > anchor.nextRun + intervalMillis) 0L else intervalMillis - ((now - anchor.started) % intervalMillis)
            }.ifEmpty { listOf(intervalMillis) }.first()
            val started = fixed.anchor.map { it.started }.ifEmpty { listOf(now) }.first()
            Decision.Continue(FixedState(listOf(FixedAnchor(started, now + delayMillis)), fixed.count + 1), fixed.count, delayMillis.milliseconds)
        }

        /**
         * Recurs without end with delays of [base] multiplied by [factor] to the power of the recurrence count, so
         * `base`, `base * factor` and so on. Its output is the delay.
         */
        public fun exponential(base: Duration, factor: Double = 2.0): Schedule<Any?, Duration> = Schedule(0) { state, _, _ ->
            val attempt = state as Int
            val growth = Math.pow(factor, attempt.toDouble())
            val delay = if (base == Duration.ZERO) Duration.ZERO else if (growth.isFinite()) base * growth else Duration.INFINITE
            Decision.Continue(attempt + 1, delay, delay)
        }

        /** Recurs without end with delays that follow the Fibonacci sequence from [one], [one]. Its output is the delay. */
        public fun fibonacci(one: Duration): Schedule<Any?, Duration> = Schedule(one to one) { state, _, _ ->
            val (current, next) = state as Pair<Duration, Duration>
            Decision.Continue(next to current + next, current, current)
        }

        /** Recurs without end with delays of [base], twice [base], three times [base] and so on. Its output is the delay. */
        public fun linear(base: Duration): Schedule<Any?, Duration> = Schedule(1) { state, _, _ ->
            val attempt = state as Int
            Decision.Continue(attempt + 1, base * attempt, base * attempt)
        }

        /** Recurs once for each of [delays], in order, waiting that delay, and then stops. An empty list never recurs. */
        public fun fromDelays(delays: List<Duration>): Schedule<Any?, Duration> =
            Schedule(delays) { state, _, _ ->
                val remaining = state as List<Duration>
                if (remaining.isEmpty()) Decision.Done(Duration.ZERO) else Decision.Continue(remaining.drop(1), remaining.first(), remaining.first())
            }

        /**
         * Recurs without delay until [duration] has elapsed since the first step. Its output is the elapsed time.
         * Effect TS 3 calls this `recurUpTo`.
         */
        public fun during(duration: Duration): Schedule<Any?, Duration> = elapsed.whileOutput { it < duration }

        /** Recurs without end and without delay. Its output is its input. */
        public fun <A> identity(): Schedule<A, A> = Schedule(Unit) { _, input, _ -> Decision.Continue(Unit, input, Duration.ZERO) }

        /** Recurs without delay while the input matches [predicate]. Its output is its input. */
        public fun <A> recurWhile(predicate: (A) -> Boolean): Schedule<A, A> = identity<A>().whileOutput(predicate)

        /** Recurs without delay until the input matches [predicate]. Its output is its input. */
        public fun <A> recurUntil(predicate: (A) -> Boolean): Schedule<A, A> = identity<A>().untilOutput(predicate)

        /** Recurs without end and without delay. Its output is the state, starting at [initial] and advanced by [next]. */
        public fun <S> unfold(initial: S, next: (S) -> S): Schedule<Any?, S> =
            Schedule(initial) { state, _, _ -> Decision.Continue(next(state as S), state, Duration.ZERO) }
    }
}

private class FixedAnchor(val started: Long, val nextRun: Long)

private class FixedState(val anchor: List<FixedAnchor>, val count: Int)

private sealed interface Side {
    class Active(val state: Any?) : Side

    class Finished(val output: Any?) : Side
}

private fun <In, Out> Schedule<In, Out>.stepSide(side: Side, input: In, tick: ScheduleTick): Decision<Out> = when (side) {
    is Side.Active -> step(side.state, input, tick)
    is Side.Finished -> Decision.Done(side.output as Out)
}

private fun sideAfter(decision: Decision<*>): Side = when (decision) {
    is Decision.Continue -> Side.Active(decision.state)
    is Decision.Done -> Side.Finished(decision.output)
}

/**
 * Continues while both schedules continue and waits the longer of their delays. It stops as soon as either stops. Its
 * output pairs both outputs. Effect TS 3 calls this `intersect`.
 *
 * ```kotlin
 * val atMostThreeRetries = Schedule.exponential(200.milliseconds) and Schedule.recurs(3)
 * ```
 */
public infix fun <In, A, B> Schedule<In, A>.and(that: Schedule<In, B>): Schedule<In, Pair<A, B>> =
    Schedule(Pair<Side, Side>(Side.Active(initial), Side.Active(that.initial))) { state, input, tick ->
        val (left, right) = state as Pair<Side, Side>
        val first = stepSide(left, input, tick)
        val second = that.stepSide(right, input, tick)
        val output = first.output to second.output
        if (first is Decision.Continue && second is Decision.Continue) {
            Decision.Continue(sideAfter(first) to sideAfter(second), output, maxOf(first.delay, second.delay))
        } else {
            Decision.Done(output)
        }
    }

/**
 * Continues while either schedule continues and waits the shorter delay of those still continuing. Its output pairs
 * both outputs, and a side that has stopped keeps its last output. Effect TS 3 calls this `union`.
 */
public infix fun <In, A, B> Schedule<In, A>.or(that: Schedule<In, B>): Schedule<In, Pair<A, B>> =
    Schedule(Pair<Side, Side>(Side.Active(initial), Side.Active(that.initial))) { state, input, tick ->
        val (left, right) = state as Pair<Side, Side>
        val first = stepSide(left, input, tick)
        val second = that.stepSide(right, input, tick)
        val output = first.output to second.output
        val delays = listOf(first, second).filterIsInstance<Decision.Continue<*>>().map { it.delay }
        if (delays.isEmpty()) Decision.Done(output) else Decision.Continue(sideAfter(first) to sideAfter(second), output, delays.min())
    }

/** Runs this schedule until it stops, then [that] schedule. Effect TS 4 calls this `concat`. */
public infix fun <In, Out> Schedule<In, Out>.andThen(that: Schedule<In, Out>): Schedule<In, Out> =
    Schedule(Pair<Side, Side>(Side.Active(initial), Side.Active(that.initial))) { state, input, tick ->
        val (left, right) = state as Pair<Side, Side>
        when (val first = stepSide(left, input, tick)) {
            is Decision.Continue -> Decision.Continue(sideAfter(first) to right, first.output, first.delay)
            is Decision.Done -> when (val second = that.stepSide(right, input, tick)) {
                is Decision.Continue -> Decision.Continue(sideAfter(first) to sideAfter(second), second.output, second.delay)
                is Decision.Done -> second
            }
        }
    }

/** Stops at the first input that does not match [predicate]. */
public fun <In, Out> Schedule<In, Out>.whileInput(predicate: (In) -> Boolean): Schedule<In, Out> =
    Schedule(initial) { state, input, tick ->
        val decision = step(state, input, tick)
        if (predicate(input)) decision else Decision.Done(decision.output)
    }

/** Stops at the first input that matches [predicate]. */
public fun <In, Out> Schedule<In, Out>.untilInput(predicate: (In) -> Boolean): Schedule<In, Out> = whileInput { !predicate(it) }

/** Outputs its input in place of its own output. The decisions and delays stay the same. */
public fun <In, Out> Schedule<In, Out>.passthrough(): Schedule<In, In> = Schedule(initial) { state, input, tick ->
    when (val decision = step(state, input, tick)) {
        is Decision.Continue -> Decision.Continue(decision.state, input, decision.delay)
        is Decision.Done -> Decision.Done(input)
    }
}
