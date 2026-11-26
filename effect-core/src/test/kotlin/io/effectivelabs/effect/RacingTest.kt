package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class RacingTest {
    @Test
    fun `race returns the first success and waits for the loser finalizer`() = withRuntime { runtime ->
        val loserInside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val loser: Effect<String, String> = loserInside.reach().andThen(Effect.never)
            .ensuring(Effect.sleep(20.milliseconds).andThen(Effect.sync { log.add("loser finalized") }))
        val winner: Effect<String, String> = loserInside.awaitBlocked().map { "winner" }
        assertEquals(Exit.Success("winner"), runtime.runExit(loser.race(winner).ensuring(Effect.sync { log.add("race returned") })))
        assertEquals(listOf("loser finalized", "race returned"), log.toList())
    }

    @Test
    fun `a failure does not win the race while another contender is still running`() = withRuntime { runtime ->
        val failed = Checkpoint()
        val failing: Effect<String, String> = Effect.fail("lost").ensuring(failed.reach())
        val slow: Effect<String, String> = failed.awaitReached().andThen(Effect.sleep(5.milliseconds)).map { "slow" }
        assertEquals(Exit.Success("slow"), runtime.runExit(failing.race(slow)))
        assertEquals(Exit.Success("slow"), runtime.runExit(slow.race(Effect.fail("lost"))))
    }

    @Test
    fun `race fails with every failure when all contenders fail`() = withRuntime { runtime ->
        val left: Effect<String, String> = Effect.sleep(2.milliseconds).andThen(Effect.fail("left"))
        val right: Effect<String, String> = Effect.fail("right")
        val cause = runtime.runExit(left.race(right)).cause()
        assertEquals(setOf("left", "right"), cause.failures.toSet())
        assertTrue(!cause.hasInterrupts() && !cause.hasDies(), "cause was $cause")
    }

    @Test
    fun `raceAll returns the first success and interrupts and awaits every loser`() = withRuntime { runtime ->
        val losersInside = CountDownLatch(4)
        val finalized = AtomicInteger()
        val contenders = (0..4).map { n ->
            if (n == 2) {
                Effect.sync { check(losersInside.await(10, TimeUnit.SECONDS)) }.map { "contender $n" }
            } else {
                Effect.sync { losersInside.countDown() }.andThen(Effect.never)
                    .ensuring(Effect.sleep(10.milliseconds).andThen(Effect.sync { finalized.incrementAndGet() }))
            }
        }
        val program = Effect.raceAll(contenders).flatMap { winner -> Effect.sync { winner to finalized.get() } }
        assertEquals("contender 2" to 4, runtime.runValue(program))
    }

    @Test
    fun `raceAll skips failures and fails only when every contender fails`() = withRuntime { runtime ->
        val contenders: List<Effect<Int, String>> = listOf(Effect.fail("a"), Effect.sleep(5.milliseconds).map { 2 }, Effect.fail("c"))
        assertEquals(Exit.Success(2), runtime.runExit(Effect.raceAll(contenders)))
        val failing: List<Effect<Int, String>> = listOf(Effect.fail("a"), Effect.sleep(2.milliseconds).andThen(Effect.fail("b")), Effect.fail("c"))
        assertEquals(setOf("a", "b", "c"), runtime.runExit(Effect.raceAll(failing)).cause().failures.toSet())
    }

    @Test
    fun `raceFirst returns the first completion even when it is a failure and awaits the loser`() = withRuntime { runtime ->
        val loserInside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val loser: Effect<String, String> = loserInside.reach().andThen(Effect.never)
            .ensuring(Effect.sleep(10.milliseconds).andThen(Effect.sync { log.add("loser finalized") }))
        val failing: Effect<String, String> = loserInside.awaitBlocked().andThen(Effect.fail("first"))
        val exit = runtime.runExit(loser.raceFirst(failing).ensuring(Effect.sync { log.add("raceFirst returned") }))
        assertEquals(Cause.fail("first"), exit.cause())
        assertEquals(listOf("loser finalized", "raceFirst returned"), log.toList())
        assertEquals(Exit.Success("fast"), runtime.runExit(Effect.never.raceFirst(Effect.success("fast"))))
    }

    @Test
    fun `interrupting a race interrupts and awaits both contenders`() = withRuntime { runtime ->
        val bothInside = CountDownLatch(2)
        val finalized = AtomicInteger()
        val contender = Effect.sync { bothInside.countDown() }.andThen(Effect.never)
            .ensuring(Effect.sleep(10.milliseconds).andThen(Effect.sync { finalized.incrementAndGet() }))
        val program = effect<Pair<Exit<Nothing, Nothing>, Int>, Nothing> {
            val fiber = contender.race(contender).fork().bind()
            Effect.sync { check(bothInside.await(10, TimeUnit.SECONDS)) }.bind()
            val exit = fiber.interrupt().bind()
            exit to Effect.sync { finalized.get() }.bind()
        }
        val (exit, finalizedWhenReturned) = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(2, finalizedWhenReturned)
    }

    @Test
    fun `disconnect lets an interruption return without waiting for the finalizer`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val finalized = Checkpoint()
        val subject = inside.reach().andThen(Effect.never).ensuring(release.pass().andThen(finalized.reach())).disconnect()
        val program = effect<Pair<Exit<Nothing, Nothing>, Boolean>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitBlocked().bind()
            val exit = fiber.interrupt().bind()
            exit to Effect.sync { finalized.isReached() }.bind()
        }
        val (exit, finalizedBeforeReturn) = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(false, finalizedBeforeReturn)
        release.openNow()
        finalized.awaitReachedNow()
    }

    @Test
    fun `a race with a disconnected loser returns without waiting for the loser finalizer`() = withRuntime { runtime ->
        val loserInside = Checkpoint()
        val release = Gate()
        val finalized = Checkpoint()
        val loser: Effect<String, Nothing> = loserInside.reach().andThen(Effect.never).ensuring(release.pass().andThen(finalized.reach()))
        val winner = loserInside.awaitBlocked().map { "winner" }
        assertEquals("winner", runtime.runValue(loser.disconnect().race(winner)))
        assertEquals(false, finalized.isReached())
        release.openNow()
        finalized.awaitReachedNow()
    }

    @Test
    fun `races with random timings always return one winner after releasing every loser`() = withRuntime { runtime ->
        val random = Random.seeded(5772L)
        repeat(500) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val works = List(4) { random.nextBetween(0, 3_000) }
            val failing = random.nextBetween(0, 4)
            val contenders = (0..3).map { n ->
                Effect.acquireUseRelease(
                    Effect.sync { acquired.incrementAndGet() },
                    { Effect.sync { spin(works[n]) }.andThen(if (n == failing) Effect.fail("contender $n failed") else Effect.success(n)) },
                    { _ -> Effect.sync { released.incrementAndGet() } },
                )
            }
            val raced = if (iteration % 2 == 0) Effect.raceAll(contenders) else contenders[0].race(contenders[1]).race(contenders[2].race(contenders[3]))
            val exit = runtime.runExit(raced.flatMap { winner -> Effect.sync { winner to released.get() } })
            val (winner, releasedWhenReturned) = when (exit) {
                is Exit.Success -> exit.value
                is Exit.Failure -> kotlin.test.fail("iteration $iteration failed with ${exit.cause.pretty()}")
            }
            assertTrue(winner in 0..3 && winner != failing, "iteration $iteration won with $winner")
            assertEquals(acquired.get(), releasedWhenReturned, "iteration $iteration")
        }
    }
}
