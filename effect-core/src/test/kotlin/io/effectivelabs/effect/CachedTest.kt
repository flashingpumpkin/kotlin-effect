package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CachedTest {
    @Test
    fun `the source runs once for many simultaneous callers and they all receive the same outcome`() {
        val probe = Probe()
        val runs = AtomicInteger()
        val gate = probe.value(Latch.make())
        val source = Effect.sync { runs.incrementAndGet() }.andThen(gate.await()).map { Any() }
        val get = probe.value(source.cached())
        val callers = (1..10).map { probe.fork(get) }
        probe.awaitSuspended(*callers.toTypedArray())
        assertEquals(1, runs.get())
        probe.value(gate.open())
        val values = callers.map { succeeded(probe.exitOf(it)) }
        values.forEach { assertSame(values.first(), it) }
        assertSame(values.first(), probe.value(get))
        assertEquals(1, runs.get())
    }

    @Test
    fun `the outer effect allocates a separate cache each time it runs`() {
        val probe = Probe()
        val runs = AtomicInteger()
        val allocate = Effect.sync { runs.incrementAndGet() }.cached()
        assertEquals(1, probe.value(probe.value(allocate)))
        assertEquals(2, probe.value(probe.value(allocate)))
        assertEquals(2, runs.get())
    }

    @Test
    fun `failures and defects are cached as well as successes`() {
        val probe = Probe()
        val runs = AtomicInteger()
        val failing = probe.value(Effect.sync { runs.incrementAndGet() }.andThen(Effect.fail("bad")).cached())
        assertEquals(Exit.fail("bad"), probe.runtime.runExit(failing))
        assertEquals(Exit.fail("bad"), probe.runtime.runExit(failing))
        val dying = probe.value(Effect.sync { runs.incrementAndGet() }.andThen(Effect.die(IllegalStateException("bug"))).cached())
        assertDefect(probe.runtime.runExit(dying), IllegalStateException::class.java)
        assertDefect(probe.runtime.runExit(dying), IllegalStateException::class.java)
        assertEquals(2, runs.get())
    }

    @Test
    fun `interrupting the computing fiber does not poison the cache and a waiting caller computes again`() {
        val probe = Probe()
        val runs = AtomicInteger()
        val gate = probe.value(Latch.make())
        val get = probe.value(Effect.sync { runs.incrementAndGet() }.flatMap { run -> gate.await().map { run } }.cached())
        val leader = probe.fork(get)
        probe.awaitSuspended(leader)
        val follower = probe.fork(get)
        probe.awaitSuspended(follower)
        assertInterrupted(probe.interrupt(leader))
        probe.value(gate.open())
        assertEquals(2, succeeded(probe.exitOf(follower)))
        assertEquals(2, probe.value(get))
        assertEquals(2, runs.get())
    }

    @Test
    fun `cachedWithTTL recomputes once the time to live has passed on the runtime clock`() {
        val clock = FakeClock()
        val probe = Probe(clock)
        val runs = AtomicInteger()
        val get = probe.value(Effect.sync { runs.incrementAndGet() }.cachedWithTTL(10.seconds))
        assertEquals(1, probe.value(get))
        probe.value(Effect.sleep(9.seconds))
        assertEquals(1, probe.value(get))
        probe.value(Effect.sleep(1.seconds))
        assertEquals(2, probe.value(get))
        assertEquals(2, probe.value(get))
        clock.advance(10.seconds)
        assertEquals(3, probe.value(get))
    }

    @Test
    fun `cachedInvalidateWithTTL drops the cached value on invalidate`() {
        val probe = Probe(FakeClock())
        val runs = AtomicInteger()
        val (get, invalidate) = probe.value(Effect.sync { runs.incrementAndGet() }.cachedInvalidateWithTTL(1.seconds))
        assertEquals(1, probe.value(get))
        assertEquals(1, probe.value(get))
        probe.value(invalidate)
        assertEquals(2, probe.value(get))
        probe.value(Effect.sleep(1.seconds))
        assertEquals(3, probe.value(get))
    }

    @Test
    fun `the source completes once under many callers and random interruption`() {
        val probe = Probe()
        val random = Random.seeded(31337)
        val started = AtomicInteger()
        val completed = AtomicInteger()
        val source = Effect.sync { started.incrementAndGet() }
            .andThen(Effect.sleep(1.milliseconds))
            .andThen(Effect.sync { completed.incrementAndGet(); 42 }.uninterruptible())
        val get = probe.value(source.cached())
        val callers = (1..300).map { probe.fork(get) }
        callers.forEach { fiber ->
            if (random.nextBetween(0, 3) == 0) probe.value(fiber.interruptFork())
            if (random.nextBetween(0, 30) == 0) Thread.sleep(1)
        }
        val exits = callers.map { probe.exitOf(it) }
        assertEquals(42, probe.value(get))
        assertEquals(1, completed.get())
        assertTrue(started.get() >= 1)
        exits.forEach { exit -> if (exit is Exit.Success) assertEquals(42, exit.value) else assertInterrupted(exit) }
    }
}
