package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class QueueTest {
    @Test
    fun `every queue rejects a capacity below one as a defect`() {
        val probe = Probe()
        assertDefect(probe.runtime.runExit(Queue.bounded<Int>(0)), IllegalArgumentException::class.java)
        assertDefect(probe.runtime.runExit(Queue.dropping<Int>(-1)), IllegalArgumentException::class.java)
        assertDefect(probe.runtime.runExit(Queue.sliding<Int>(0)), IllegalArgumentException::class.java)
    }

    @Test
    fun `a bounded queue makes offers wait while full and completes them in arrival order`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<Int>(1))
        assertTrue(probe.value(queue.offer(0)))
        val first = probe.fork(queue.offer(1))
        probe.awaitSuspended(first)
        val second = probe.fork(queue.offer(2))
        probe.awaitSuspended(second)
        assertEquals(1, probe.value(queue.size()))
        assertEquals(0, probe.value(queue.take()))
        assertTrue(succeeded(probe.exitOf(first)))
        assertTrue(probe.isRunning(second))
        assertEquals(1, probe.value(queue.take()))
        assertTrue(succeeded(probe.exitOf(second)))
        assertEquals(2, probe.value(queue.take()))
    }

    @Test
    fun `offerAll on a bounded queue waits until every item is in`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<Int>(2))
        val offering = probe.fork(queue.offerAll(listOf(1, 2, 3, 4, 5)))
        probe.awaitSuspended(offering)
        assertEquals(listOf(1, 2), probe.value(queue.takeAll()))
        probe.awaitSuspended(offering)
        assertTrue(probe.isRunning(offering))
        assertEquals(listOf(3), probe.value(queue.takeUpTo(1)))
        assertEquals(listOf(4, 5), probe.value(queue.takeUpTo(10)))
        assertTrue(succeeded(probe.exitOf(offering)))
        assertEquals(0, probe.value(queue.size()))
    }

    @Test
    fun `a dropping queue returns false and drops the new item when full`() {
        val probe = Probe()
        val queue = probe.value(Queue.dropping<Int>(2))
        assertTrue(probe.value(queue.offer(1)))
        assertTrue(probe.value(queue.offer(2)))
        assertFalse(probe.value(queue.offer(3)))
        assertFalse(probe.value(queue.offerAll(listOf(4, 5))))
        assertEquals(listOf(1, 2), probe.value(queue.takeAll()))
    }

    @Test
    fun `a sliding queue drops the oldest item and returns true`() {
        val probe = Probe()
        val queue = probe.value(Queue.sliding<Int>(2))
        assertTrue(probe.value(queue.offerAll(listOf(1, 2, 3))))
        assertTrue(probe.value(queue.offer(4)))
        assertEquals(listOf(3, 4), probe.value(queue.takeAll()))
    }

    @Test
    fun `an unbounded queue never waits`() {
        val probe = Probe()
        val queue = probe.value(Queue.unbounded<Int>())
        assertTrue(probe.value(queue.offerAll(1..10_000)))
        assertTrue(probe.value(queue.offer(10_001)))
        assertEquals(10_001, probe.value(queue.size()))
        assertEquals((1..10_001).toList(), probe.value(queue.takeAll()))
    }

    @Test
    fun `take waits while empty and takers are served in arrival order`() {
        val probe = Probe()
        val queue = probe.value(Queue.unbounded<String>())
        val first = probe.fork(queue.take())
        probe.awaitSuspended(first)
        val second = probe.fork(queue.take())
        probe.awaitSuspended(second)
        assertTrue(probe.value(queue.offerAll(listOf("a", "b"))))
        assertEquals("a", succeeded(probe.exitOf(first)))
        assertEquals("b", succeeded(probe.exitOf(second)))
    }

    @Test
    fun `takeAll, takeUpTo and poll never wait on an empty queue`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<Int>(4))
        assertEquals(listOf(), probe.value(queue.takeAll()))
        assertEquals(listOf(), probe.value(queue.takeUpTo(3)))
        assertEquals(Failure(Queue.Empty), probe.value(queue.poll()))
        probe.value(queue.offer(8))
        assertEquals(Success(8), probe.value(queue.poll()))
    }

    @Test
    fun `an interrupted take is removed and loses no item`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<Int>(2))
        val taker = probe.fork(queue.take())
        probe.awaitSuspended(taker)
        assertInterrupted(probe.interrupt(taker))
        probe.value(queue.offer(5))
        assertEquals(Success(5), probe.value(queue.poll()))
    }

    @Test
    fun `a taker interrupted in the same instant it receives an item either keeps it or puts it back`() {
        val probe = Probe()
        val outcomes = (1..300).map {
            val queue = probe.value(Queue.bounded<Int>(1))
            val taker = probe.fork(queue.take())
            probe.awaitSuspended(taker)
            raceOnThreads({ probe.value(queue.offer(7)) }, { probe.value(taker.interruptFork()) })
            when (val exit = probe.exitOf(taker)) {
                is Exit.Success -> assertEquals(listOf(), probe.value(queue.takeAll()))
                is Exit.Failure -> assertEquals(listOf(7), probe.value(queue.takeAll()))
            }
            probe.exitOf(taker) is Exit.Success
        }
        assertTrue(outcomes.any { !it }, "expected some interrupted takers")
    }

    @Test
    fun `an interrupted offer is removed and its item never enters the queue`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<Int>(1))
        probe.value(queue.offer(1))
        val offering = probe.fork(queue.offer(2))
        probe.awaitSuspended(offering)
        val behind = probe.fork(queue.offer(3))
        probe.awaitSuspended(behind)
        assertInterrupted(probe.interrupt(offering))
        assertEquals(1, probe.value(queue.take()))
        assertTrue(succeeded(probe.exitOf(behind)))
        assertEquals(listOf(3), probe.value(queue.takeAll()))
    }

    @Test
    fun `shutdown interrupts waiting and later operations`() {
        val probe = Probe()
        val full = probe.value(Queue.bounded<Int>(1))
        probe.value(full.offer(1))
        val offering = probe.fork(full.offer(2))
        val empty = probe.value(Queue.bounded<Int>(1))
        val taking = probe.fork(empty.take())
        probe.awaitSuspended(offering, taking)

        assertFalse(probe.value(full.isShutdown()))
        probe.value(full.shutdown())
        probe.value(empty.shutdown())
        probe.value(empty.shutdown())
        assertInterrupted(probe.exitOf(offering))
        assertInterrupted(probe.exitOf(taking))
        assertTrue(probe.value(full.isShutdown()))
        assertInterrupted(probe.runtime.runExit(full.offer(3)))
        assertInterrupted(probe.runtime.runExit(full.offerAll(listOf(3))))
        assertInterrupted(probe.runtime.runExit(full.take()))
        assertInterrupted(probe.runtime.runExit(full.takeAll()))
        assertInterrupted(probe.runtime.runExit(full.takeUpTo(1)))
        assertInterrupted(probe.runtime.runExit(full.poll()))
        assertInterrupted(probe.runtime.runExit(full.size()))
        val dropping = probe.value(Queue.dropping<Int>(1))
        probe.value(dropping.shutdown())
        assertInterrupted(probe.runtime.runExit(dropping.offer(1)))
    }

    @Test
    fun `no item is lost or duplicated under many fibers and random interruption`() {
        val probe = Probe()
        val random = Random.seeded(424242)
        val queue = probe.value(Queue.bounded<Int>(4))
        val producers = (1..300).map { item ->
            probe.fork(if (item % 3 == 0) Effect.sleep(1.milliseconds).andThen(queue.offer(item)) else queue.offer(item))
        }
        val consumers = (1..250).map { index ->
            probe.fork(if (index % 4 == 0) Effect.sleep(1.milliseconds).andThen(queue.take()) else queue.take())
        }
        (producers + consumers).shuffled(java.util.Random(1)).forEach { fiber ->
            if (random.nextBetween(0, 4) == 0) probe.value(fiber.interruptFork())
            if (random.nextBetween(0, 30) == 0) Thread.sleep(1)
        }
        val drained = ArrayList<Int>()
        while (producers.any { probe.isRunning(it) }) {
            drained += probe.value(queue.takeAll())
            Thread.sleep(1)
        }
        consumers.forEach { probe.value(it.interruptFork()) }
        val consumerExits = consumers.map { probe.exitOf(it) }
        drained += probe.value(queue.takeAll())

        val taken = consumerExits.filterIsInstance<Exit.Success<Int>>().map { it.value }
        val received = taken + drained
        val producerExits = producers.map { probe.exitOf(it) }
        val offered = producerExits.withIndex().filter { it.value is Exit.Success }.map { it.index + 1 }
        assertEquals(received.size, received.toSet().size, "an item was duplicated")
        assertTrue(received.toSet().containsAll(offered), "an item was lost: ${offered - received.toSet()}")
        assertTrue((1..300).toSet().containsAll(received))
        consumerExits.filterIsInstance<Exit.Failure<Nothing>>().forEach { assertInterrupted(it) }
        producerExits.filterIsInstance<Exit.Failure<Nothing>>().forEach { assertInterrupted(it) }
        assertTrue(taken.isNotEmpty() && producerExits.any { it is Exit.Failure })
    }

    @Test
    fun `shutdown ends only the wait of each waiting fiber, which can observe it and carry on`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<Int>(1))
        val takers = (1..20).map { probe.fork(queue.take().exit().map { exit -> exit is Exit.Failure && exit.cause.hasInterruptsOnly() }) }
        probe.awaitSuspended(*takers.toTypedArray())
        probe.value(queue.shutdown())
        takers.forEach { assertTrue(succeeded(probe.exitOf(it))) }
    }

    @Test
    fun `a wait that starts while the queue shuts down never hangs`() {
        val probe = Probe()
        repeat(300) {
            val full = probe.value(Queue.bounded<Int>(1))
            val empty = probe.value(Queue.bounded<Int>(1))
            probe.value(full.offer(0))
            val fibers = ArrayList<Fiber<*, *>>()
            raceOnThreads(
                { probe.value(full.shutdown().andThen(empty.shutdown())) },
                { fibers += probe.fork(full.offerAll(listOf(1, 2))); fibers += probe.fork(empty.take()) },
            )
            fibers.forEach { assertInterrupted(probe.exitOf(it)) }
        }
    }

    @Test
    fun `a queue holds null items`() {
        val probe = Probe()
        val queue = probe.value(Queue.bounded<String?>(2))
        probe.value(queue.offerAll(listOf(null, "a")))
        assertEquals(null, probe.value(queue.take()))
        assertEquals(Success("a"), probe.value(queue.poll()))
    }

    @Test
    fun `a sliding queue under concurrent offers accepts every offer and keeps the latest items of each producer in order`() {
        val probe = Probe()
        repeat(50) {
            val capacity = 4
            val queue = probe.value(Queue.sliding<Pair<Int, Int>>(capacity))
            val producers = (1..8).map { producer ->
                probe.fork(Effect.forEach(1..200) { index -> queue.offer(producer to index) })
            }
            producers.forEach { producer -> assertTrue(succeeded(probe.exitOf(producer)).all { it }) }
            val kept = probe.value(queue.takeAll())
            assertEquals(capacity, kept.size)
            kept.groupBy({ it.first }, { it.second }).values.forEach { indices ->
                assertEquals((200 - indices.size + 1..200).toList(), indices)
            }
        }
    }

    @Test
    fun `a sliding queue under concurrent offers and takes never exceeds its capacity, duplicates nothing and keeps each producer's order`() {
        val probe = Probe()
        val capacity = 3
        val queue = probe.value(Queue.sliding<Int>(capacity))
        val taken = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val overfull = java.util.concurrent.atomic.AtomicInteger()
        val producers = (0 until 6).map { producer ->
            probe.fork(Effect.forEach(0 until 300) { index -> queue.offer(producer * 1000 + index) })
        }
        val consumer = probe.fork(
            Effect.forEach(1..800) {
                queue.size().map { if (it > capacity) overfull.incrementAndGet() }
                    .andThen(queue.takeUpTo(2)).map { taken.addAll(it) }
            },
        )
        (producers + consumer).forEach { succeeded(probe.exitOf(it)) }
        val received = taken.toList() + probe.value(queue.takeAll())
        assertEquals(0, overfull.get())
        assertEquals(received.size, received.toSet().size)
        received.groupBy { it / 1000 }.values.forEach { items -> assertEquals(items.sorted(), items) }
    }
}
