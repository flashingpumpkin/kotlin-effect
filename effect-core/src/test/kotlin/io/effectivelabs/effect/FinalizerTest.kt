package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class FinalizerTest {
    private fun <A> interruptInside(runtime: EffectRuntime, inside: Checkpoint, subject: Effect<A, Any?>): Exit<A, Any?> =
        runtime.runValue(
            effect {
                val fiber = subject.fork().bind()
                inside.awaitBlocked().bind()
                fiber.interrupt().bind()
            },
        )

    @Test
    fun `ensuring runs its finalizer on success, failure, defect and interruption`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        assertEquals(Exit.Success(1), runtime.runExit(Effect.success(1).ensuring(Effect.sync { log.add("success") })))
        assertEquals(Cause.fail("e"), runtime.runExit(Effect.fail("e").ensuring(Effect.sync { log.add("failure") })).cause())
        val boom = IllegalStateException("boom")
        assertEquals(Cause.die(boom), runtime.runExit(Effect.die(boom).ensuring(Effect.sync { log.add("defect") })).cause())
        val inside = Checkpoint()
        val exit = interruptInside(runtime, inside, inside.reach().andThen(Effect.never).ensuring(Effect.sync { log.add("interruption") }))
        assertTrue(exit.isInterruption())
        assertEquals(listOf("success", "failure", "defect", "interruption"), log.toList())
    }

    @Test
    fun `onExit passes the exit of the effect to the finalizer`() = withRuntime { runtime ->
        val seen = CopyOnWriteArrayList<Exit<Any?, Any?>>()
        val boom = IllegalStateException("boom")
        runtime.runExit(Effect.success(1).onExit { exit -> Effect.sync { seen.add(exit) } })
        runtime.runExit(Effect.fail("e").onExit { exit -> Effect.sync { seen.add(exit) } })
        runtime.runExit(Effect.die(boom).onExit { exit -> Effect.sync { seen.add(exit) } })
        val inside = Checkpoint()
        interruptInside(runtime, inside, inside.reach().andThen(Effect.never).onExit { exit -> Effect.sync { seen.add(exit) } })
        assertEquals(listOf(Exit.Success(1), Exit.Failure(Cause.fail("e")), Exit.Failure(Cause.die(boom))), seen.take(3))
        assertTrue(seen[3].isInterruption())
        assertEquals(4, seen.size)
    }

    @Test
    fun `onError runs with the cause on failure, defect and interruption but not on success`() = withRuntime { runtime ->
        val seen = CopyOnWriteArrayList<Cause<Any?>>()
        val boom = IllegalStateException("boom")
        runtime.runExit(Effect.success(1).onError { cause -> Effect.sync { seen.add(cause) } })
        runtime.runExit(Effect.fail("e").onError { cause -> Effect.sync { seen.add(cause) } })
        runtime.runExit(Effect.die(boom).onError { cause -> Effect.sync { seen.add(cause) } })
        val inside = Checkpoint()
        interruptInside(runtime, inside, inside.reach().andThen(Effect.never).onError { cause -> Effect.sync { seen.add(cause) } })
        assertEquals(listOf<Cause<Any?>>(Cause.fail("e"), Cause.die(boom)), seen.take(2))
        assertTrue(seen[2].hasInterruptsOnly())
        assertEquals(3, seen.size)
    }

    @Test
    fun `nested finalizers run innermost first`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        fun nested(effect: Effect<Any?, Any?>) = effect
            .ensuring(Effect.sync { log.add("inner") })
            .onExit { Effect.sync { log.add("middle") } }
            .ensuring(Effect.sync { log.add("outer") })
        runtime.runExit(nested(Effect.success(1)))
        runtime.runExit(nested(Effect.fail("e")))
        val inside = Checkpoint()
        interruptInside(runtime, inside, nested(inside.reach().andThen(Effect.never)))
        assertEquals(List(3) { listOf("inner", "middle", "outer") }.flatten(), log.toList())
    }

    @Test
    fun `acquireUseRelease passes the exit of use to release`() = withRuntime { runtime ->
        val seen = CopyOnWriteArrayList<Pair<String, Exit<Any?, Any?>>>()
        val boom = IllegalStateException("boom")
        fun bracket(use: (String) -> Effect<Any?, Any?>) =
            Effect.acquireUseRelease(Effect.success("resource"), use) { resource, exit -> Effect.sync { seen.add(resource to exit) } }
        assertEquals(Exit.Success("used resource"), runtime.runExit(bracket { Effect.success("used $it") }))
        assertEquals(Cause.fail("e"), runtime.runExit(bracket { Effect.fail("e") }).cause())
        assertEquals(Cause.die(boom), runtime.runExit(bracket { Effect.die(boom) }).cause())
        assertEquals(Cause.die(boom), runtime.runExit(bracket { throw boom }).cause())
        val inside = Checkpoint()
        assertTrue(interruptInside(runtime, inside, bracket { inside.reach().andThen(Effect.never) }).isInterruption())
        assertEquals(
            listOf(
                "resource" to Exit.Success("used resource"),
                "resource" to Exit.Failure(Cause.fail("e")),
                "resource" to Exit.Failure(Cause.die(boom)),
                "resource" to Exit.Failure(Cause.die(boom)),
            ),
            seen.take(4),
        )
        assertTrue(seen[4].second.isInterruption())
        assertEquals(5, seen.size)
    }

    @Test
    fun `acquire is uninterruptible and an interrupted acquire is released without running use`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val log = CopyOnWriteArrayList<String>()
        val bracket = Effect.acquireUseRelease(
            inside.reach().andThen(release.pass()).andThen(Effect.sync { log.add("acquired"); "resource" }),
            { Effect.sync { log.add("used") } },
            { resource, exit -> Effect.sync { log.add("released $resource interrupted=${exit.isInterruption()}") } },
        )
        val program = effect<Exit<Boolean, Nothing>, Nothing> {
            val fiber = bracket.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interruptFork().bind()
            release.open().bind()
            fiber.await().bind()
        }
        assertTrue(runtime.runValue(program).isInterruption())
        assertEquals(listOf("acquired", "released resource interrupted=true"), log.toList())
    }

    @Test
    fun `release does not run when acquire fails`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val bracket = Effect.acquireUseRelease(
            Effect.fail("acquire failed"),
            { _: String -> Effect.sync { log.add("used") } },
            { _ -> Effect.sync { log.add("released") } },
        )
        assertEquals(Cause.fail("acquire failed"), runtime.runExit(bracket).cause())
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `a finalizer that dies after success turns the result into that defect`() = withRuntime { runtime ->
        val boom = IllegalStateException("finalizer died")
        assertEquals(Cause.die(boom), runtime.runExit(Effect.success(1).ensuring(Effect.die(boom))).cause())
        assertEquals(Cause.die(boom), runtime.runExit(Effect.success(1).ensuring(Effect.sync { throw boom })).cause())
        val bracket = Effect.acquireUseRelease(Effect.success(1), { Effect.success(2) }, { _ -> Effect.die(boom) })
        assertEquals(Cause.die(boom), runtime.runExit(bracket).cause())
    }

    @Test
    fun `a finalizer that dies after a failure keeps the failure and adds the defect`() = withRuntime { runtime ->
        val boom = IllegalStateException("finalizer died")
        val expected = Cause.fail("original").combine(Cause.die(boom))
        assertEquals(expected, runtime.runExit(Effect.fail("original").ensuring(Effect.die(boom))).cause())
        val bracket = Effect.acquireUseRelease(Effect.success(1), { Effect.fail("original") }, { _ -> Effect.die(boom) })
        assertEquals(expected, runtime.runExit(bracket).cause())
    }

    @Test
    fun `a finalizer is uninterruptible even when the fiber is interrupted again while it runs`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val finalizing = Checkpoint()
        val release = Gate()
        val log = CopyOnWriteArrayList<String>()
        val subject = inside.reach().andThen(Effect.never).ensuring(
            finalizing.reach().andThen(release.pass()).andThen(Effect.sleep(5.milliseconds)).andThen(Effect.sync { log.add("finalizer completed") }),
        )
        val program = effect<Exit<Nothing, Nothing>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interruptFork().bind()
            finalizing.awaitBlocked().bind()
            fiber.interruptFork().bind()
            release.open().bind()
            fiber.await().bind()
        }
        assertTrue(runtime.runValue(program).isInterruption())
        assertEquals(listOf("finalizer completed"), log.toList())
    }

    @Test
    fun `interrupting brackets at random points releases every acquired resource exactly once`() = withRuntime { runtime ->
        val random = Random.seeded(3141L)
        repeat(1_000) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val finalizedOuter = AtomicInteger()
            val enteredOuter = AtomicInteger()
            val acquireWork = random.nextBetween(0, 1_000)
            val useWork = random.nextBetween(0, 1_000)
            val delay = random.nextBetween(0, 3_000)
            val bracket = Effect.acquireUseRelease(
                Effect.sync { spin(acquireWork); acquired.incrementAndGet() },
                { Effect.sync { spin(useWork) }.andThen(Effect.never) },
                { _ -> Effect.sync { released.incrementAndGet() } },
            )
            val subject = Effect.uninterruptibleMask { restore ->
                Effect.sync { enteredOuter.incrementAndGet() }
                    .andThen(restore(bracket).exit())
                    .flatMap { exit -> Effect.sync { finalizedOuter.incrementAndGet() }.andThen(Effect.done(exit)) }
            }
            val program = subject.fork().flatMap { fiber -> Effect.sync { spin(delay) }.andThen(fiber.interrupt()) }
            val exit = runtime.runValue(program)
            assertTrue(exit.isInterruption(), "iteration $iteration ended with $exit")
            assertEquals(acquired.get(), released.get(), "iteration $iteration")
            assertTrue(released.get() <= 1, "iteration $iteration released ${released.get()} times")
            assertEquals(enteredOuter.get(), finalizedOuter.get(), "iteration $iteration")
        }
    }
}
