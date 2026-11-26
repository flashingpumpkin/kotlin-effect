package io.effectivelabs.effect.test

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.and
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.race
import io.effectivelabs.effect.repeat
import io.effectivelabs.effect.retry
import io.effectivelabs.effect.timeout
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class TestRuntimeTest {
    private data object TimedOut

    private data object Boom

    private fun at(offset: Duration): Instant = Instant.EPOCH.plus(offset.toJavaDuration())

    @Test
    fun `a sleep under runSync completes without real delay and elapsed equals the sleep`() {
        val runtime = TestRuntime.create()
        val started = System.nanoTime()
        assertEquals(Success(Unit), runtime.runSync(Effect.sleep(1.hours)))
        assertTrue((System.nanoTime() - started).let { it < 5.seconds.inWholeNanoseconds }, "took real time")
        assertEquals(1.hours, runtime.clock.elapsed())
        assertEquals(emptyList(), runtime.clock.sleeps())
    }

    @Test
    fun `a sleep of zero or less returns at once without registering a sleeper`() {
        val runtime = TestRuntime.create()
        runtime.runSync(Effect.sleep(Duration.ZERO).andThen(Effect.sleep((-1).seconds)))
        assertEquals(Duration.ZERO, runtime.clock.elapsed())
    }

    @Test
    fun `sequential sleeps add up`() {
        val runtime = TestRuntime.create()
        runtime.runSync(Effect.sleep(1.seconds).andThen(Effect.sleep(2.seconds)).andThen(Effect.sleep(3.seconds)))
        assertEquals(6.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `two forked fibers wake in wake-time order and elapsed is the longer sleep`() {
        val runtime = TestRuntime.create()
        val woken = CopyOnWriteArrayList<Pair<String, Instant>>()
        fun sleeper(name: String, duration: Duration): Effect<Unit, Nothing> =
            Effect.sleep(duration).andThen(Effect.now()).map { woken.add(name to it) }.asUnit()
        runtime.runSync(
            effect<Unit, Nothing> {
                val slow = sleeper("slow", 3.seconds).fork().bind()
                val fast = sleeper("fast", 1.seconds).fork().bind()
                slow.join().bind()
                fast.join().bind()
            },
        )
        assertEquals(listOf("fast" to at(1.seconds), "slow" to at(3.seconds)), woken.toList())
        assertEquals(3.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `timeout of a hanging effect fails with the timeout error at exactly the timeout`() {
        val runtime = TestRuntime.create()
        val result = runtime.runSync(Effect.never.timeout(5.seconds) { TimedOut })
        assertEquals(TimedOut, expectFailure(result))
        assertEquals(5.seconds, runtime.clock.elapsed())
        assertEquals(emptyList(), runtime.clock.sleeps())
    }

    @Test
    fun `a timeout that is not reached leaves no sleeper behind`() {
        val runtime = TestRuntime.create()
        val result = runtime.runSync(Effect.sleep(1.seconds).map { 7 }.timeout(10.seconds) { TimedOut })
        assertEquals(7, expectSuccess(result))
        assertEquals(1.seconds, runtime.clock.elapsed())
        assertEquals(emptyList(), runtime.clock.sleeps())
    }

    @Test
    fun `exponential backoff with recurs 3 and no jitter elapses 200 plus 400 plus 800 ms`() {
        val runtime = TestRuntime.create()
        val attempts = CopyOnWriteArrayList<Instant>()
        val failing = Effect.now().map { attempts.add(it) }.andThen(Effect.fail(Boom))
        val result = runtime.runSync(failing.retry(Schedule.exponential(200.milliseconds) and Schedule.recurs(3)))
        assertEquals(Boom, expectFailure(result))
        assertEquals(listOf(at(Duration.ZERO), at(200.milliseconds), at(600.milliseconds), at(1400.milliseconds)), attempts.toList())
        assertEquals(1400.milliseconds, runtime.clock.elapsed())
    }

    @Test
    fun `retry with backoff inside a timeout finishes on virtual time`() {
        val runtime = TestRuntime.create()
        val started = System.nanoTime()
        val result = runtime.runSync(
            Effect.fail(Boom).retry(Schedule.exponential(200.milliseconds) and Schedule.recurs(3)).timeout(10.seconds) { TimedOut },
        )
        assertEquals(Boom, expectFailure(result))
        assertEquals(1400.milliseconds, runtime.clock.elapsed())
        assertTrue(System.nanoTime() - started < 5.seconds.inWholeNanoseconds, "took real time")
    }

    @Test
    fun `repeat with a spaced schedule runs at each interval up to its bound`() {
        val runtime = TestRuntime.create()
        val runs = CopyOnWriteArrayList<Instant>()
        val result = runtime.runSync(Effect.now().map { runs.add(it) }.repeat(Schedule.spaced(1.seconds) and Schedule.recurs(4)))
        assertEquals(4 to 4, expectSuccess(result))
        assertEquals((0..4).map { at(it.seconds) }, runs.toList())
        assertEquals(4.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `after runFork time moves only through adjust which wakes due sleepers and leaves the rest`() {
        val runtime = TestRuntime.create()
        val woken = CopyOnWriteArrayList<String>()
        listOf("five" to 5.seconds, "one" to 1.seconds, "three" to 3.seconds).forEach { (name, duration) ->
            runtime.runFork(Effect.sleep(duration).andThen(Effect.sync { woken.add(name) }))
        }
        runtime.clock.adjust(Duration.ZERO)
        assertEquals(listOf(at(1.seconds), at(3.seconds), at(5.seconds)), runtime.clock.sleeps())
        runtime.clock.adjust(3.seconds)
        assertEquals(listOf("one", "three"), woken.toList())
        assertEquals(listOf(at(5.seconds)), runtime.clock.sleeps())
        assertEquals(3.seconds, runtime.clock.elapsed())
        runtime.clock.setTime(at(10.seconds))
        assertEquals(listOf("one", "three", "five"), woken.toList())
        assertEquals(10.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `adjust wakes a fiber again when its next sleep falls inside the window`() {
        val runtime = TestRuntime.create()
        val ticks = AtomicInteger()
        runtime.runFork(Effect.sync { ticks.incrementAndGet() }.repeat(Schedule.spaced(1.seconds)))
        runtime.clock.adjust(3500.milliseconds)
        assertEquals(4, ticks.get())
        assertEquals(listOf(at(4.seconds)), runtime.clock.sleeps())
        runtime.close()
    }

    @Test
    fun `adjust returns only after woken fibers have run to their next suspension`() {
        val runtime = TestRuntime.create()
        val done = AtomicBoolean(false)
        runtime.runFork(
            Effect.sleep(1.seconds)
                .andThen(Effect.sync { Thread.sleep(100) })
                .andThen(Effect.sync { done.set(true) })
                .andThen(Effect.sleep(1.hours)),
        )
        runtime.clock.adjust(1.seconds)
        assertTrue(done.get(), "adjust returned before the woken fiber reached its next sleep")
        assertEquals(listOf(at(1.seconds + 1.hours)), runtime.clock.sleeps())
        runtime.close()
    }

    @Test
    fun `an interrupted sleep leaves no entry in sleeps`() {
        val runtime = TestRuntime.create()
        val fiber = runtime.runFork(Effect.sleep(10.seconds))
        runtime.clock.adjust(Duration.ZERO)
        assertEquals(listOf(at(10.seconds)), runtime.clock.sleeps())
        val exit = expectSuccess(runtime.runSync(fiber.interrupt()))
        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasInterruptsOnly())
        assertEquals(emptyList(), runtime.clock.sleeps())
        assertEquals(Duration.ZERO, runtime.clock.elapsed())
    }

    @Test
    fun `the same seed gives the same jittered delays`() {
        fun delays(seed: Long): List<Instant> {
            val runtime = TestRuntime.create(seed)
            val attempts = CopyOnWriteArrayList<Instant>()
            val failing = Effect.now().map { attempts.add(it) }.andThen(Effect.fail(Boom))
            runtime.runSync(failing.retry(Schedule.exponential(100.milliseconds).jittered() and Schedule.recurs(5)))
            return attempts.toList()
        }
        val first = delays(42)
        assertEquals(6, first.size)
        assertEquals(first, delays(42))
        assertNotEquals(first, delays(7))
        assertNotEquals((0..5).map { at(100.milliseconds * ((1 shl it) - 1)) }, first)
    }

    @Test
    fun `Effect now reads virtual time`() {
        val runtime = TestRuntime.create()
        assertEquals(Success(Instant.EPOCH), runtime.runSync(Effect.now()))
        val later = Instant.parse("2030-01-01T00:00:00Z")
        runtime.clock.setTime(later)
        assertEquals(Success(later), runtime.runSync(Effect.now()))
        assertEquals(Success(later.plusSeconds(90 * 60)), runtime.runSync(Effect.sleep(90.seconds * 60).andThen(Effect.now())))
    }

    @Test
    fun `a fiber blocked in sync holds virtual time still`() {
        val runtime = TestRuntime.create()
        val blocking = Effect.sync { Thread.sleep(100) }.map { "blocking" }
        val sleeping = Effect.sleep(1.hours).map { "sleeping" }
        assertEquals(Success("blocking"), runtime.runSync(blocking.race(sleeping)))
        assertEquals(Duration.ZERO, runtime.clock.elapsed())
    }

    @Test
    fun `expectSuccess returns the value and rejects a failure`() {
        assertEquals(3, expectSuccess(Success(3)))
        val thrown = assertFailsWith<AssertionError> { expectSuccess(Failure("bad")) }
        assertTrue(thrown.message.orEmpty().contains("bad"))
    }

    @Test
    fun `expectFailure returns the error and rejects a success`() {
        assertEquals("bad", expectFailure(Failure("bad")))
        val thrown = assertFailsWith<AssertionError> { expectFailure(Success(3)) }
        assertTrue(thrown.message.orEmpty().contains("3"))
    }
}
