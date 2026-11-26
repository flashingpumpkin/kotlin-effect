package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LatchTest {
    @Test
    fun `await waits while the latch is closed and open releases every waiter`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        val waiters = (1..3).map { probe.fork(latch.await()) }
        probe.awaitSuspended(*waiters.toTypedArray())
        assertTrue(waiters.all { probe.isRunning(it) })
        probe.value(latch.open())
        waiters.forEach { succeeded(probe.exitOf(it)) }
    }

    @Test
    fun `await returns at once when the latch is already open`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        probe.value(latch.open())
        assertEquals(Unit, probe.value(latch.await()))
        assertEquals(Unit, probe.value(latch.await()))
    }

    @Test
    fun `close makes later await calls wait again`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        probe.value(latch.open())
        probe.value(latch.close())
        val waiter = probe.fork(latch.await())
        probe.awaitSuspended(waiter)
        assertTrue(probe.isRunning(waiter))
        probe.value(latch.open())
        succeeded(probe.exitOf(waiter))
    }

    @Test
    fun `whenOpen waits for the latch and then runs the effect`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        val ran = AtomicInteger()
        val gated = probe.fork(latch.whenOpen(Effect.sync { ran.incrementAndGet() }.andThen(Effect.fail("after"))))
        probe.awaitSuspended(gated)
        assertEquals(0, ran.get())
        probe.value(latch.open())
        assertEquals(Exit.fail("after"), probe.exitOf(gated))
        assertEquals(1, ran.get())
    }

    @Test
    fun `an interrupted waiter ends in interruption and does not run the gated effect`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        val ran = AtomicInteger()
        val gated = probe.fork(latch.whenOpen(Effect.sync { ran.incrementAndGet() }))
        probe.awaitSuspended(gated)
        assertInterrupted(probe.interrupt(gated))
        probe.value(latch.open())
        assertEquals(0, ran.get())
    }

    @Test
    fun `every waiter that is not interrupted passes exactly once under random interruption`() {
        val probe = Probe()
        val random = Random.seeded(7)
        val latch = probe.value(Latch.make())
        val passes = java.util.concurrent.atomic.AtomicIntegerArray(300)
        val fibers = (0 until 300).map { index ->
            probe.fork(Effect.uninterruptibleMask { restore -> restore(latch.await()).andThen(Effect.sync { passes.incrementAndGet(index) }) })
        }
        fibers.forEachIndexed { index, fiber ->
            if (random.nextBoolean()) probe.value(fiber.interruptFork())
            if (index == 150) probe.value(latch.open())
            if (random.nextBetween(0, 20) == 0) Thread.sleep(1)
        }
        probe.value(latch.open())
        val exits = fibers.map { probe.exitOf(it) }
        exits.filterIsInstance<Exit.Failure<Nothing>>().forEach { assertInterrupted(it) }
        exits.forEachIndexed { index, exit ->
            assertTrue(passes[index] <= 1, "fiber $index passed ${passes[index]} times")
            if (exit is Exit.Success) assertEquals(1, passes[index], "fiber $index succeeded without passing")
        }
        assertTrue(exits.any { it is Exit.Failure } && exits.any { it is Exit.Success })
    }

    @Test
    fun `close on a closed latch keeps its waiters, so a later open still releases them`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        val waiter = probe.fork(latch.await())
        probe.awaitSuspended(waiter)
        probe.value(latch.close())
        probe.value(latch.open())
        succeeded(probe.exitOf(waiter))
    }

    @Test
    fun `a waiter released by open passes even when close swaps the latch at the same instant`() {
        val probe = Probe()
        repeat(300) {
            val latch = probe.value(Latch.make())
            val waiter = probe.fork(latch.await())
            probe.awaitSuspended(waiter)
            raceOnThreads({ probe.value(latch.open()) }, { probe.value(latch.close()) })
            succeeded(probe.exitOf(waiter))
        }
    }

    @Test
    fun `each close after an open gives a fresh closed latch that the next open releases`() {
        val probe = Probe()
        val latch = probe.value(Latch.make())
        repeat(3) {
            val waiter = probe.fork(latch.await())
            probe.awaitSuspended(waiter)
            probe.value(latch.open())
            succeeded(probe.exitOf(waiter))
            assertEquals(Unit, probe.value(latch.await()))
            probe.value(latch.close())
        }
    }
}
