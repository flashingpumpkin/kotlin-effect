package io.effectivelabs.effect.test

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Latch
import io.effectivelabs.effect.Queue
import io.effectivelabs.effect.Semaphore
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEach
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class BlockedFiberClockTest {
    private val iterations = 200

    private fun at(offset: Duration): Instant = Instant.EPOCH.plus(offset.toJavaDuration())

    private fun metronome(): Effect<Nothing, Nothing> = Effect.sleep(500.milliseconds).andThen(Effect.sleep(1.seconds).forever())

    @Test
    fun `a fiber handed a semaphore permit is not overtaken by virtual time`() {
        repeat(iterations) {
            val runtime = TestRuntime.create()
            val acquired = CopyOnWriteArrayList<Instant>()
            val rounds = 3
            val program = effect<Unit, Nothing> {
                val semaphore = Semaphore.make(1).bind()
                val ticking = metronome().fork().bind()
                val turn = semaphore.withPermit(Effect.now().map { acquired.add(it) }.andThen(Effect.sleep(1.seconds)))
                val contenders = (1..2).map { Effect.forEach(1..rounds) { turn }.fork().bind() }
                contenders.forEach { it.join().bind() }
                ticking.interrupt().bind()
            }
            expectSuccess(runtime.runSync(program))
            assertEquals((0 until 2 * rounds).map { at(it.seconds) }, acquired.toList(), "iteration $it")
        }
    }

    @Test
    fun `a producer and a consumer on a bounded queue see exact virtual times on both sides`() {
        repeat(iterations) {
            val runtime = TestRuntime.create()
            val puts = CopyOnWriteArrayList<Instant>()
            val takes = CopyOnWriteArrayList<Instant>()
            val items = 6
            val program = effect<Unit, Nothing> {
                val queue = Queue.bounded<Int>(1).bind()
                val consumer = Effect.forEach(1..items) {
                    queue.take().andThen(Effect.now()).map { takes.add(it) }.andThen(Effect.sleep(2.seconds))
                }.fork().bind()
                val producer = Effect.forEach(1..items) { item ->
                    Effect.sleep(1.seconds).andThen(queue.offer(item)).andThen(Effect.now()).map { puts.add(it) }
                }.fork().bind()
                producer.join().bind()
                consumer.join().bind()
            }
            expectSuccess(runtime.runSync(program))
            assertEquals((1..items).map { at((if (it <= 3) it else 2 * it - 3).seconds) }, puts.toList(), "puts in iteration $it")
            assertEquals((1..items).map { at((2 * it - 1).seconds) }, takes.toList(), "takes in iteration $it")
        }
    }

    @Test
    fun `a fiber waiting on a latch resumes at the virtual time the latch opens`() {
        repeat(iterations) {
            val runtime = TestRuntime.create()
            val program = effect<Instant, Nothing> {
                val latch = Latch.make().bind()
                Effect.sleep(1.seconds).andThen(latch.open()).andThen(Effect.sleep(1.seconds)).fork().bind()
                latch.await().bind()
                Effect.now().bind()
            }
            assertEquals(at(1.seconds), expectSuccess(runtime.runSync(program)), "iteration $it")
        }
    }

    @Test
    fun `adjust does not move past a fiber that a latch has just released`() {
        repeat(iterations) {
            val runtime = TestRuntime.create()
            val resumed = CopyOnWriteArrayList<Instant>()
            val latch = expectSuccess(runtime.runSync(Latch.make()))
            runtime.runFork(latch.await().andThen(Effect.now()).map { resumed.add(it) })
            runtime.runFork(Effect.sleep(1.seconds).andThen(latch.open()).andThen(Effect.sleep(1.seconds)))
            runtime.clock.adjust(5.seconds)
            assertEquals(listOf(at(1.seconds)), resumed.toList(), "iteration $it")
            runtime.close()
        }
    }
}
