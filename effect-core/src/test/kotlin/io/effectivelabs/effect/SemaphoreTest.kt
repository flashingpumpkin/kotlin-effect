package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SemaphoreTest {
    @Test
    fun `make rejects a negative count and take, release and withPermits reject a non-positive count as defects`() {
        val probe = Probe()
        assertDefect(probe.runtime.runExit(Semaphore.make(-1)), IllegalArgumentException::class.java)
        val semaphore = probe.value(Semaphore.make(0))
        assertEquals(0, probe.value(semaphore.available()))
        assertDefect(probe.runtime.runExit(semaphore.take(0)), IllegalArgumentException::class.java)
        assertDefect(probe.runtime.runExit(semaphore.release(-2)), IllegalArgumentException::class.java)
        assertDefect(probe.runtime.runExit(semaphore.withPermits(0, Effect.unit)), IllegalArgumentException::class.java)
    }

    @Test
    fun `take reduces the available permits and release restores them`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(3))
        probe.value(semaphore.take(2))
        assertEquals(1, probe.value(semaphore.available()))
        probe.value(semaphore.release(2))
        assertEquals(3, probe.value(semaphore.available()))
    }

    @Test
    fun `take waits until enough permits are released`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(1))
        val waiter = probe.fork(semaphore.take(3))
        probe.awaitSuspended(waiter)
        probe.value(semaphore.release(1))
        assertTrue(probe.isRunning(waiter))
        assertEquals(2, probe.value(semaphore.available()))
        probe.value(semaphore.release(1))
        assertEquals(Unit, succeeded(probe.exitOf(waiter)))
        assertEquals(0, probe.value(semaphore.available()))
    }

    @Test
    fun `permits are granted in arrival order and a large request at the head is not overtaken`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(2))
        val log = CopyOnWriteArrayList<String>()
        probe.value(semaphore.take(2))
        val large = probe.fork(semaphore.take(2).andThen(Effect.sync { log.add("large") }))
        probe.awaitSuspended(large)
        val small = probe.fork(semaphore.take(1).andThen(Effect.sync { log.add("small") }))
        probe.awaitSuspended(small)

        probe.value(semaphore.release(1))
        assertEquals(1, probe.value(semaphore.available()))
        assertTrue(probe.isRunning(small))

        probe.value(semaphore.release(1))
        succeeded(probe.exitOf(large))
        assertTrue(probe.isRunning(small))

        probe.value(semaphore.release(1))
        succeeded(probe.exitOf(small))
        assertEquals(listOf("large", "small"), log.toList())
    }

    @Test
    fun `an interrupted waiter is removed from the queue and takes no permits`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(0))
        val first = probe.fork(semaphore.take(2))
        probe.awaitSuspended(first)
        val second = probe.fork(semaphore.take(1))
        probe.awaitSuspended(second)

        assertInterrupted(probe.interrupt(first))
        probe.value(semaphore.release(1))
        succeeded(probe.exitOf(second))
        assertEquals(0, probe.value(semaphore.available()))
    }

    @Test
    fun `a waiter interrupted in the same instant it is granted permits either keeps them or returns them`() {
        val probe = Probe()
        val outcomes = (1..300).map {
            val semaphore = probe.value(Semaphore.make(0))
            val waiter = probe.fork(semaphore.take(2))
            probe.awaitSuspended(waiter)
            raceOnThreads({ probe.value(semaphore.release(2)) }, { probe.value(waiter.interruptFork()) })
            val exit = probe.exitOf(waiter)
            assertEquals(if (exit is Exit.Success) 0 else 2, probe.value(semaphore.available()))
            exit is Exit.Success
        }
        assertTrue(outcomes.any { !it }, "expected some interrupted waiters")
    }

    @Test
    fun `withPermits returns its permits on success, failure, defect and interruption`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(2))
        assertEquals(7, succeeded(probe.runtime.runExit(semaphore.withPermits(2, Effect.success(7)))))
        assertEquals(2, probe.value(semaphore.available()))
        assertIs<Exit.Failure<String>>(probe.runtime.runExit(semaphore.withPermits(2, Effect.fail("boom"))))
        assertEquals(2, probe.value(semaphore.available()))
        assertDefect(probe.runtime.runExit(semaphore.withPermits(1, Effect.die(IllegalStateException()))), IllegalStateException::class.java)
        assertEquals(2, probe.value(semaphore.available()))

        val entered = CountDownLatch(1)
        val holder = probe.fork(semaphore.withPermits(2, Effect.sync { entered.countDown() }.andThen(Effect.never)))
        entered.await()
        assertEquals(0, probe.value(semaphore.available()))
        assertInterrupted(probe.interrupt(holder))
        assertEquals(2, probe.value(semaphore.available()))
    }

    @Test
    fun `withPermits waits interruptibly and leaks nothing when interrupted while waiting`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(1))
        val ran = AtomicInteger()
        probe.value(semaphore.take(1))
        val waiter = probe.fork(semaphore.withPermit(Effect.sync { ran.incrementAndGet() }))
        probe.awaitSuspended(waiter)
        assertInterrupted(probe.interrupt(waiter))
        probe.value(semaphore.release(1))
        assertEquals(1, probe.value(semaphore.available()))
        assertEquals(0, ran.get())
    }

    @Test
    fun `withPermits runs at most the permitted number of effects at once`() {
        val probe = Probe()
        val semaphore = probe.value(Semaphore.make(2))
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val work = semaphore.withPermit(
            Effect.sync { peak.accumulateAndGet(running.incrementAndGet(), ::maxOf) }
                .andThen(Effect.sleep(2.milliseconds))
                .andThen(Effect.sync { running.decrementAndGet() }),
        )
        probe.value(Effect.forEach(1..20, Concurrency.Unbounded) { work })
        assertTrue(peak.get() in 1..2, "peak was ${peak.get()}")
        assertEquals(2, probe.value(semaphore.available()))
    }

    @Test
    fun `permits are conserved under many fibers and random interruption`() {
        val probe = Probe()
        val random = Random.seeded(20261125)
        val total = 4
        val semaphore = probe.value(Semaphore.make(total))
        val inUse = AtomicInteger()
        val overdrawn = AtomicInteger()
        val fibers = (1..300).map { index ->
            val permits = random.nextBetween(1, total + 1)
            val critical = Effect.acquireUseRelease(
                Effect.sync { if (inUse.addAndGet(permits) > total) overdrawn.incrementAndGet() },
                { if (index % 3 == 0) Effect.sleep(1.milliseconds) else Effect.yieldNow },
                { Effect.sync { inUse.addAndGet(-permits) } },
            )
            val program = if (index % 2 == 0) {
                semaphore.withPermits(permits, critical)
            } else {
                Effect.uninterruptibleMask { restore ->
                    restore(semaphore.take(permits)).andThen(restore(critical).ensuring(semaphore.release(permits)))
                }
            }
            probe.fork(program)
        }
        fibers.forEach { fiber ->
            if (random.nextBetween(0, 3) == 0) probe.value(fiber.interruptFork())
            if (random.nextBetween(0, 20) == 0) Thread.sleep(1)
        }
        val exits = fibers.map { probe.exitOf(it) }
        assertTrue(exits.any { it is Exit.Failure }, "expected some interruptions")
        assertTrue(exits.any { it is Exit.Success }, "expected some successes")
        assertEquals(total, probe.value(semaphore.available()))
        assertEquals(0, overdrawn.get())
        assertEquals(0, inUse.get())
        assertFalse(exits.any { it is Exit.Failure && !it.cause.hasInterruptsOnly() })
    }
}
