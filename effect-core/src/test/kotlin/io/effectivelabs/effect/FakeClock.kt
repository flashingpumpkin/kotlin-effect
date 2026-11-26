package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.toJavaDuration

internal class FakeClock(start: Instant = Instant.parse("2026-01-01T00:00:00Z")) : Clock {
    private val lock = Any()
    private var now: Instant = start
    private val slept = mutableListOf<Duration>()

    val delays: List<Duration> get() = synchronized(lock) { slept.toList() }

    override fun instant(): Instant = synchronized(lock) { now }

    override fun nanoTime(): Long = synchronized(lock) { now.epochSecond * 1_000_000_000L + now.nano }

    override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.sync {
        synchronized(lock) {
            slept.add(duration)
            now = now.plus(duration.toJavaDuration())
        }
    }

    fun advance(duration: Duration) {
        synchronized(lock) { now = now.plus(duration.toJavaDuration()) }
    }
}

internal fun <A, E> runWith(clock: FakeClock, effect: Effect<A, E>, seed: Long = 42): Result<A, E> =
    EffectRuntime.create(clock = clock, random = Random.seeded(seed)).use { it.runSync(effect) }

internal fun <A, E> exitWith(clock: FakeClock, effect: Effect<A, E>): Exit<A, E> =
    EffectRuntime.create(clock = clock, random = Random.seeded(42)).use { it.runExit(effect) }

internal fun <A> Result<A, *>.successValue(): A = when (this) {
    is Success -> value
    is Failure -> fail("expected a success, got the failure $reason")
}

internal class Observed<Out>(val delays: List<Duration>, val outputs: List<Out>, val runs: Int)

internal fun <In, Out> observe(schedule: Schedule<In, Out>, inputs: List<In>, clock: FakeClock = FakeClock(), seed: Long = 42): Observed<Out> {
    val outputs = CopyOnWriteArrayList<Out>()
    val runs = AtomicInteger()
    val recording = schedule.map { outputs.add(it); it } and Schedule.recurs(inputs.size - 1)
    runWith(clock, Effect.sync { inputs[runs.getAndIncrement()] }.repeat(recording), seed).successValue()
    return Observed(clock.delays, outputs.toList(), runs.get())
}
