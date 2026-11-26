package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeferredTest {
    @Test
    fun `await returns a value completed before it`() = withRuntime { runtime ->
        val program = Deferred.make<Int, Nothing>().flatMap { deferred -> deferred.succeed(1).andThen(deferred.await()) }
        assertEquals(1, runtime.runValue(program))
    }

    @Test
    fun `await blocks until the value is completed`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val program = effect<Pair<FiberStatus<Int, Nothing>, Int>, Nothing> {
            val deferred = Deferred.make<Int, Nothing>().bind()
            val waiter = inside.reach().andThen(deferred.await()).fork().bind()
            inside.awaitBlocked().bind()
            val status = waiter.status().bind()
            deferred.succeed(2).bind()
            status to waiter.join().bind()
        }
        assertEquals(FiberStatus.Running to 2, runtime.runValue(program))
    }

    @Test
    fun `complete succeeds once and the first outcome wins`() = withRuntime { runtime ->
        val program = effect<List<Any?>, Nothing> {
            val deferred = Deferred.make<Int, String>().bind()
            val first = deferred.succeed(1).bind()
            val second = deferred.succeed(2).bind()
            val third = deferred.fail("late").bind()
            val fourth = deferred.complete(Effect.success(4)).bind()
            listOf(first, second, third, fourth, deferred.await().result().bind())
        }
        assertEquals(listOf(true, false, false, false, Success(1)), runtime.runValue(program))
    }

    @Test
    fun `fail, failCause, die, done and complete hand their outcome to the waiter`() = withRuntime { runtime ->
        val boom = IllegalStateException("boom")
        val outcomes: List<Pair<(Deferred<Int, String>) -> Effect<Boolean, Nothing>, Exit<Int, String>>> = listOf(
            { d: Deferred<Int, String> -> d.fail("failed") } to Exit.Failure(Cause.fail("failed")),
            { d: Deferred<Int, String> -> d.failCause(Cause.fail("a").combine(Cause.fail("b"))) } to Exit.Failure(Cause.fail("a").combine(Cause.fail("b"))),
            { d: Deferred<Int, String> -> d.die(boom) } to Exit.Failure(Cause.die(boom)),
            { d: Deferred<Int, String> -> d.done(Exit.Success(5)) } to Exit.Success(5),
            { d: Deferred<Int, String> -> d.done(Exit.fail("done failed")) } to Exit.Failure(Cause.fail("done failed")),
            { d: Deferred<Int, String> -> d.complete(Effect.success(6)) } to Exit.Success(6),
        )
        outcomes.forEach { (complete, expected) ->
            val inside = Checkpoint()
            val program = effect<Exit<Int, String>, Nothing> {
                val deferred = Deferred.make<Int, String>().bind()
                val waiter = inside.reach().andThen(deferred.await()).fork().bind()
                inside.awaitBlocked().bind()
                complete(deferred).bind()
                waiter.await().bind()
            }
            assertEquals(expected, runtime.runValue(program))
        }
    }

    @Test
    fun `interrupt makes every waiter fail with an interruption it can recover from`() = withRuntime { runtime ->
        val program = effect<List<Boolean>, Nothing> {
            val deferred = Deferred.make<Int, Nothing>().bind()
            val waiters = Effect.forEach(1..3) {
                deferred.await().map { false }.catchCause { cause -> Effect.success(cause.hasInterruptsOnly()) }.fork()
            }.bind()
            deferred.interrupt().bind()
            Fiber.joinAll(waiters).bind()
        }
        assertEquals(listOf(true, true, true), runtime.runValue(program))
    }

    @Test
    fun `isDone and poll report the state`() = withRuntime { runtime ->
        val program = effect<List<Any>, Nothing> {
            val deferred = Deferred.make<Int, Nothing>().bind()
            val doneBefore = deferred.isDone().bind()
            val pollBefore = deferred.poll().bind()
            deferred.succeed(3).bind()
            val doneAfter = deferred.isDone().bind()
            val polled = when (val after = deferred.poll().bind()) {
                is Success -> after.value.bind()
                is Failure -> -1
            }
            listOf(doneBefore, pollBefore, doneAfter, polled)
        }
        assertEquals(listOf(false, Failure(Deferred.Pending), true, 3), runtime.runValue(program))
    }

    @Test
    fun `many waiters all receive the same value`() = withRuntime { runtime ->
        val waiting = CountDownLatch(200)
        val program = effect<List<Int>, Nothing> {
            val deferred = Deferred.make<Int, Nothing>().bind()
            val waiters = Effect.forEach(1..200) { n -> Effect.sync { waiting.countDown() }.andThen(deferred.await()).map { it + n }.fork() }.bind()
            Effect.sync { check(waiting.await(10, TimeUnit.SECONDS)) }.bind()
            deferred.succeed(1_000).bind()
            Fiber.joinAll(waiters).bind()
        }
        assertEquals((1..200).map { it + 1_000 }, runtime.runValue(program))
    }

    @Test
    fun `an interrupted waiter ends interrupted while the other waiters still receive the value`() = withRuntime { runtime ->
        val interruptedInside = Checkpoint()
        val program = effect<Pair<Exit<Int, Nothing>, Int>, Nothing> {
            val deferred = Deferred.make<Int, Nothing>().bind()
            val interrupted = interruptedInside.reach().andThen(deferred.await()).fork().bind()
            val other = deferred.await().fork().bind()
            interruptedInside.awaitBlocked().bind()
            val exit = interrupted.interrupt().bind()
            deferred.succeed(9).bind()
            exit to other.join().bind()
        }
        val (exit, otherValue) = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(9, otherValue)
    }

    @Test
    fun `an interrupted waiter is removed from the deferred`() = withRuntime { runtime ->
        val deferred = runtime.runValue(Deferred.make<Int, Nothing>())
        val reference = waitThenInterrupt(runtime, deferred)
        var attempts = 0
        while (reference.get() != null && attempts < 100) {
            System.gc()
            Thread.sleep(10)
            attempts++
        }
        assertNull(reference.get(), "the interrupted waiter is still reachable from the deferred")
        assertEquals(false, runtime.runValue(deferred.isDone()))
    }

    private fun waitThenInterrupt(runtime: EffectRuntime, deferred: Deferred<Int, Nothing>): WeakReference<Fiber<Int, Nothing>> {
        val inside = Checkpoint()
        val fiber = runtime.runFork(inside.reach().andThen(deferred.await()))
        inside.awaitBlockedNow()
        assertTrue(runtime.runValue(fiber.interrupt()).isInterruption())
        return WeakReference(fiber)
    }

    @Test
    fun `waiters interrupted at random points never block the others`() = withRuntime { runtime ->
        val random = Random.seeded(8128L)
        repeat(300) { iteration ->
            val doomed = List(16) { random.nextBoolean() }
            val delay = random.nextBetween(0, 3_000)
            val program = effect<List<Exit<Int, Nothing>>, Nothing> {
                val deferred = Deferred.make<Int, Nothing>().bind()
                val waiters = Effect.forEach(0 until 16) { deferred.await().fork() }.bind()
                Effect.sync { spin(delay) }.bind()
                Effect.forEach(waiters.filterIndexed { index, _ -> doomed[index] }) { it.interrupt() }.bind()
                deferred.succeed(iteration).bind()
                Fiber.awaitAll(waiters).bind()
            }
            val exits = runtime.runValue(program)
            exits.forEachIndexed { index, exit ->
                if (doomed[index]) {
                    assertTrue(exit.isInterruption(), "iteration $iteration waiter $index ended with $exit")
                } else {
                    assertEquals(Exit.Success(iteration), exit, "iteration $iteration waiter $index")
                }
            }
        }
    }
}
