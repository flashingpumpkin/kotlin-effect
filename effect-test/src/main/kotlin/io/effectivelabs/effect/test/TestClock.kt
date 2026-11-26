@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect.test

import io.effectivelabs.effect.Clock
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.FiberId
import io.effectivelabs.effect.FiberObserver
import io.effectivelabs.effect.FiberOrigin
import io.effectivelabs.effect.InternalEffectApi
import java.time.Instant
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * A virtual clock that starts at [Instant.EPOCH]. Sleeping fibers wait until the clock reaches their wake time.
 * Time moves through [adjust] and [setTime], and on its own while a `runSync` or `runExit` call of the owning
 * [TestRuntime] is in progress and every fiber is suspended.
 *
 * A fiber counts as suspended once its thread is parked. A fiber blocked in a `java.util.concurrent` primitive can
 * be woken by that primitive without the runtime knowing, so while any fiber is blocked, time moves only after every
 * suspended fiber's thread has been seen parked on two looks a short real pause apart with no fiber event between.
 */
public class TestClock internal constructor() : Clock {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val sleepers = TreeSet(compareBy<Sleeper>({ it.wakeAt }, { it.sequence }))
    private val suspensions = HashMap<FiberId, Int>()
    private val threads = HashMap<FiberId, Thread>()
    private val blocked = HashMap<FiberId, Thread>()
    private var sequence = 0L
    private var running = 0
    private var synchronousRuns = 0
    private var generation = 0L
    private var ticking = false

    @Volatile
    private var now: Instant = Instant.EPOCH

    /** The current virtual time. */
    override fun instant(): Instant = now

    /** The virtual time in nanoseconds, for measuring elapsed time. */
    override fun nanoTime(): Long = java.time.Duration.between(Instant.EPOCH, now).toNanos()

    /** Waits until virtual time has advanced by the duration. */
    override fun sleep(duration: Duration): Effect<Unit, Nothing> = when {
        !duration.isPositive() -> Effect.unit
        duration.isInfinite() -> Effect.never
        else -> Effect.callback { resume ->
            val sleeper = lock.withLock {
                changedNow()
                Sleeper(now.plus(duration.toJavaDuration()), sequence++, resume).also { sleepers.add(it) }
            }
            Effect.sync { event { sleepers.remove(sleeper) } }
        }
    }

    /**
     * Moves the clock forward by [duration], waking due sleepers one at a time in wake-time order. Returns once every
     * fiber is suspended or finished. Call it from the test thread, never from inside a fiber.
     */
    public fun adjust(duration: Duration) {
        lock.withLock { advanceTo(now.plus(duration.toJavaDuration())) }
    }

    /** Sets the clock to [instant], waking sleepers due by then as [adjust] does. */
    public fun setTime(instant: Instant) {
        lock.withLock { advanceTo(instant) }
    }

    /** The virtual time that has passed since [Instant.EPOCH]. */
    public fun elapsed(): Duration = java.time.Duration.between(Instant.EPOCH, now).toKotlinDuration()

    /** The wake times of the pending sleeps, earliest first. */
    public fun sleeps(): List<Instant> = lock.withLock { sleepers.map { it.wakeAt } }

    internal val observer: FiberObserver = object : FiberObserver {
        override fun onStart(fiber: FiberId, origin: FiberOrigin) = event {
            running++
            if (origin == FiberOrigin.RunSync) {
                synchronousRuns++
                startTicking()
            }
        }

        override fun onSuspend(fiber: FiberId) = event {
            running--
            threads[fiber] = Thread.currentThread()
            count(fiber, 1)
        }

        override fun onResume(fiber: FiberId) = event {
            running++
            count(fiber, -1)
        }

        override fun onEnd(fiber: FiberId, origin: FiberOrigin) = event {
            running--
            threads.remove(fiber)
            suspensions.remove(fiber)
            blocked.remove(fiber)
            if (origin == FiberOrigin.RunSync) synchronousRuns--
        }

        override fun onBlocked(fiber: FiberId, thread: Thread) = event {
            blocked[fiber] = thread
        }

        override fun onUnblocked(fiber: FiberId) = event {
            blocked.remove(fiber)
        }
    }

    private fun event(change: () -> Unit) {
        lock.withLock {
            changedNow()
            change()
        }
    }

    private fun changedNow() {
        generation++
        changed.signalAll()
    }

    private fun count(fiber: FiberId, delta: Int) {
        val next = suspensions.getOrDefault(fiber, 0) + delta
        if (next == 0) suspensions.remove(fiber) else suspensions[fiber] = next
    }

    private fun startTicking() {
        if (!ticking) {
            ticking = true
            Thread.ofVirtual().name("effect-test-clock").start(::tick)
        }
    }

    private fun tick() {
        lock.withLock {
            while (synchronousRuns > 0) {
                when {
                    sleepers.isEmpty() -> changed.await()
                    awaitSettled { synchronousRuns > 0 && sleepers.isNotEmpty() } -> wake(sleepers.first())
                }
            }
            ticking = false
        }
    }

    private fun advanceTo(target: Instant) {
        awaitSettled { true }
        while (sleepers.isNotEmpty() && !sleepers.first().wakeAt.isAfter(target)) {
            wake(sleepers.first())
            awaitSettled { true }
        }
        now = target
    }

    private fun awaitSettled(wanted: () -> Boolean): Boolean {
        var looks = 0
        while (wanted()) {
            when {
                running > 0 -> changed.await()
                !allParked() -> if (looks++ < SPINS) yieldLock() else changed.awaitNanos(POLL_NANOS)
                blocked.isEmpty() -> return true
                confirmedAfterPause() -> return true
            }
        }
        return false
    }

    private fun confirmedAfterPause(): Boolean {
        val seen = generation
        val pause = if (blocked.values.all { it.isVirtual }) VIRTUAL_SETTLE_NANOS else PLATFORM_SETTLE_NANOS
        val started = System.nanoTime()
        var remaining = pause
        while (remaining > 0 && generation == seen) remaining = changed.awaitNanos(remaining)
        val overslept = System.nanoTime() - started > 2 * pause
        return !overslept && generation == seen && running == 0 && allParked()
    }

    private fun yieldLock() {
        lock.unlock()
        try {
            Thread.yield()
        } finally {
            lock.lock()
        }
    }

    private fun allParked(): Boolean = suspensions.all { (fiber, count) -> count < 0 || parked(threads.getValue(fiber)) }

    private fun parked(thread: Thread): Boolean =
        thread.state.let { it == Thread.State.WAITING || it == Thread.State.TIMED_WAITING } && !lock.hasQueuedThread(thread)

    private fun wake(sleeper: Sleeper) {
        sleepers.remove(sleeper)
        if (sleeper.wakeAt.isAfter(now)) now = sleeper.wakeAt
        sleeper.resume(Effect.unit)
    }

    private class Sleeper(val wakeAt: Instant, val sequence: Long, val resume: (Effect<Unit, Nothing>) -> Unit)

    private companion object {
        const val SPINS = 64
        val POLL_NANOS = TimeUnit.MICROSECONDS.toNanos(50)
        val VIRTUAL_SETTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1)
        val PLATFORM_SETTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(50)
    }
}
