package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InterruptionBoundaryTest {
    private fun interruptMeFromAnotherThread(): Effect<Unit, Nothing> = Effect.sync {
        val caller = Thread.currentThread()
        Thread.ofPlatform().start { caller.interrupt() }
        while (!caller.isInterrupted) Thread.onSpinWait()
    }

    @Test
    fun `a deferred interruption is raised before the success function of a fold that follows the region`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val gate = Gate()
        val continued = AtomicBoolean(false)
        val subject = inside.reach().andThen(gate.pass()).uninterruptible().matchCause({ "failed" }, { continued.set(true); "succeeded" })
        val exit = runtime.runValue(
            effect {
                val fiber = subject.fork().bind()
                inside.awaitReached().bind()
                fiber.interruptFork().bind()
                gate.open().bind()
                fiber.await().bind()
            },
        )
        assertTrue(exit.isInterruption(), "expected interruption, got $exit")
        assertFalse(continued.get())
    }

    @Test
    fun `a handler skipped by an interruption drops the typed errors and keeps the defects`() = withRuntime { runtime ->
        val boom = IllegalStateException("boom")
        val inside = Checkpoint()
        val gate = Gate()
        val failing: Effect<String, String> =
            inside.reach().andThen(gate.pass()).andThen(Effect.failCause(Cause.fail("typed").combine(Cause.die(boom)))).uninterruptible()
        val subject = failing.catchCause { Effect.success("recovered") }
        val (parent, exit) = runtime.runValue(
            effect {
                val parent = Effect.fiberId.bind()
                val fiber = subject.fork().bind()
                inside.awaitReached().bind()
                fiber.interruptFork().bind()
                gate.open().bind()
                parent to fiber.await().bind()
            },
        )
        assertEquals(Exit.Failure(Cause.die(boom).combine(Cause.interrupt(parent))), exit)
    }

    @Test
    fun `a stack overflow inside sync is a defect that catchDefect recovers`() = withRuntime { runtime ->
        val program = Effect.sync { overflowTheStack(0) }.catchDefect { Effect.success(if (it is StackOverflowError) -1 else -2) }
        assertEquals(Exit.Success(-1), runtime.runExit(program))
    }

    @Test
    fun `an external interrupt that arrives before an uninterruptible region does not cut a blocking call inside it short`() = withRuntime { runtime ->
        val finished = AtomicBoolean(false)
        val exit = runtime.runExit(interruptMeFromAnotherThread().andThen(Effect.sync { Thread.sleep(1); finished.set(true) }.uninterruptible()))
        val flagAfter = Thread.interrupted()
        assertTrue(finished.get())
        assertTrue(exit.isInterruption(), "expected interruption, got $exit")
        assertTrue(flagAfter)
    }

    @Test
    fun `an external interrupt of the caller thread taken up inside a timeout still skips a handler after it`() = withRuntime { runtime ->
        val program = interruptMeFromAnotherThread().andThen(Effect.unit.timeout(1.seconds) { "late" }).catchCause { Effect.unit }
        val exit = runtime.runExit(program)
        val flagAfter = Thread.interrupted()
        assertTrue(exit.isInterruption(), "expected interruption, got $exit")
        assertTrue(flagAfter)
    }

    @Test
    fun `a fiber interrupted out of a blocking call can be interrupted again`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val semaphore = runtime.runValue(Semaphore.make(0))
        val fiber = runtime.runFork(inside.reach().andThen(semaphore.take()))
        inside.awaitBlockedNow()
        assertTrue(runtime.runValue(fiber.interrupt()).isInterruption())
        val again = runtime.runFork(fiber.interrupt())
        val exit = runtime.exitWithin(again, 5)
        assertTrue(exit is Exit.Success && exit.value.isInterruption(), "the second interrupt returned $exit")
    }

    @Test
    fun `a child forked before a timed out effect keeps running`() {
        EffectRuntime.create(clock = FakeClock()).use { runtime ->
            val exit = runtime.runExit(
                effect {
                    val gate = Deferred.make<Int, Nothing>().bind()
                    val child = gate.await().fork().bind()
                    val timedOut = Effect.never.timeout(1.seconds) { "timed out" }.result().bind()
                    gate.succeed(7).bind()
                    timedOut to child.join().bind()
                },
            )
            assertEquals(Exit.Success(Failure("timed out") to 7), exit)
        }
    }
}
