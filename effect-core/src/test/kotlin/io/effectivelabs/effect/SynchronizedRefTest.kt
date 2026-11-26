package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SynchronizedRefTest {
    @Test
    fun `pure operations read and write the value`() {
        val probe = Probe()
        val ref = probe.value(SynchronizedRef.make(1))
        assertEquals(1, probe.value(ref.get()))
        probe.value(ref.set(2))
        assertEquals(2, probe.value(ref.getAndSet(3)))
        probe.value(ref.update { it * 10 })
        assertEquals(31, probe.value(ref.updateAndGet { it + 1 }))
        assertEquals(31, probe.value(ref.getAndUpdate { it + 1 }))
        assertEquals("was 32", probe.value(ref.modify { "was $it" to 0 }))
        assertEquals(0, probe.value(ref.get()))
    }

    @Test
    fun `effectful operations store the computed value and return the requested side`() {
        val probe = Probe()
        val ref = probe.value(SynchronizedRef.make(1))
        assertEquals(Exit.success(Unit), probe.runtime.runExit(ref.updateEffect { Effect.success(it + 1) }))
        assertEquals(Exit.success(4), probe.runtime.runExit(ref.updateAndGetEffect { Effect.success(it * 2) }))
        assertEquals(Exit.success(4), probe.runtime.runExit(ref.getAndUpdateEffect { Effect.success(it + 1) }))
        assertEquals(Exit.success("five"), probe.runtime.runExit(ref.modifyEffect { Effect.success("five" to it + 5) }))
        assertEquals(10, probe.value(ref.get()))
    }

    @Test
    fun `a failing, dying or interrupted update leaves the value unchanged and lets the next waiter proceed`() {
        val probe = Probe()
        val ref = probe.value(SynchronizedRef.make(5))
        assertEquals(Exit.fail("no"), probe.runtime.runExit(ref.updateEffect { Effect.fail("no") }))
        assertDefect(probe.runtime.runExit(ref.updateEffect<Nothing> { error("bug") }), IllegalStateException::class.java)
        assertDefect(probe.runtime.runExit(ref.update { error("bug") }), IllegalStateException::class.java)
        assertEquals(5, probe.value(ref.get()))

        val gate = probe.value(Latch.make())
        val stuck = probe.fork(ref.updateEffect { gate.await().map { 99 } })
        probe.awaitSuspended(stuck)
        val next = probe.fork(ref.update { it + 1 })
        probe.awaitSuspended(next)
        assertInterrupted(probe.interrupt(stuck))
        succeeded(probe.exitOf(next))
        assertEquals(6, probe.value(ref.get()))
    }

    @Test
    fun `effectful updates run one at a time in arrival order and pure updates wait for them`() {
        val probe = Probe()
        val ref = probe.value(SynchronizedRef.make(listOf<String>()))
        val gate = probe.value(Latch.make())
        val first = probe.fork(ref.updateEffect { current -> gate.await().map { current + "first" } })
        probe.awaitSuspended(first)
        val second = probe.fork(ref.updateEffect { current -> Effect.success(current + "second") })
        probe.awaitSuspended(second)
        val pure = probe.fork(ref.update { it + "pure" })
        probe.awaitSuspended(pure)
        assertEquals(listOf(), probe.value(ref.get()))
        probe.value(gate.open())
        listOf(first, second, pure).forEach { succeeded(probe.exitOf(it)) }
        assertEquals(listOf("first", "second", "pure"), probe.value(ref.get()))
    }

    @Test
    fun `a waiter interrupted while queued never runs its function`() {
        val probe = Probe()
        val ref = probe.value(SynchronizedRef.make(0))
        val gate = probe.value(Latch.make())
        val calls = CopyOnWriteArrayList<String>()
        val holder = probe.fork(ref.updateEffect { current -> gate.await().map { current + 1 } })
        probe.awaitSuspended(holder)
        val queued = probe.fork(ref.updateEffect { current -> Effect.sync { calls.add("queued") }.map { current + 100 } })
        probe.awaitSuspended(queued)
        assertInterrupted(probe.interrupt(queued))
        probe.value(gate.open())
        succeeded(probe.exitOf(holder))
        assertEquals(listOf(), calls.toList())
        assertEquals(1, probe.value(ref.get()))
    }

    @Test
    fun `the total equals the number of committed updates under random interruption and failure`() {
        val probe = Probe()
        val random = Random.seeded(99)
        val committed = AtomicInteger()
        val ref = probe.value(SynchronizedRef.make(0))
        val fibers = (1..300).map { index ->
            val update: Effect<Unit, String> = when (index % 5) {
                0 -> ref.updateEffect { current -> Effect.fail("refused $current") }
                1 -> ref.modifyEffect { current -> Effect.sync { committed.incrementAndGet(); Unit to current + 1 } }
                2 -> ref.updateEffect { current ->
                    Effect.sleep(1.milliseconds).andThen(Effect.sync { committed.incrementAndGet(); current + 1 })
                }
                3 -> ref.modifyEffect { current ->
                    Effect.yieldNow.andThen(Effect.sync { committed.incrementAndGet(); Unit to current + 1 })
                }
                else -> ref.updateEffect { current -> Effect.sync { committed.incrementAndGet(); current + 1 } }
            }
            probe.fork(update)
        }
        fibers.forEach { fiber ->
            if (random.nextBetween(0, 3) == 0) probe.value(fiber.interruptFork())
            if (random.nextBetween(0, 20) == 0) Thread.sleep(1)
        }
        val exits = fibers.map { probe.exitOf(it) }
        val successes = exits.count { it is Exit.Success }
        val interruptions = exits.count { it is Exit.Failure && it.cause.hasInterruptsOnly() }
        assertEquals(committed.get(), probe.value(ref.get()))
        assertTrue(successes <= committed.get(), "$successes fibers succeeded but only ${committed.get()} updates were committed")
        assertTrue(committed.get() - successes <= interruptions, "an update was committed by a fiber that neither succeeded nor was interrupted")
        assertTrue(interruptions > 0, "expected some interruptions")
        assertTrue(exits.none { it is Exit.Failure && it.cause.hasDies() })
        assertEquals(committed.get() + 1, probe.value(ref.updateAndGet { it + 1 }))
    }
}
