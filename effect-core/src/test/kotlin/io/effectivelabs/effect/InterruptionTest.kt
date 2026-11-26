package io.effectivelabs.effect

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class InterruptionTest {
    private fun interruptWhenBlocked(runtime: EffectRuntime, inside: Checkpoint, subject: Effect<Any?, Any?>): Exit<Any?, Any?> =
        runtime.runValue(
            effect {
                val fiber = subject.fork().bind()
                inside.awaitBlocked().bind()
                fiber.interrupt().bind()
            },
        )

    @Test
    fun `interrupts a fiber blocked in Effect sleep`() = withRuntime { runtime ->
        val inside = Checkpoint()
        assertTrue(interruptWhenBlocked(runtime, inside, inside.reach().andThen(Effect.sleep(30.seconds))).isInterruption())
    }

    @Test
    fun `interrupts a fiber blocked in Effect never`() = withRuntime { runtime ->
        val inside = Checkpoint()
        assertTrue(interruptWhenBlocked(runtime, inside, inside.reach().andThen(Effect.never)).isInterruption())
    }

    @Test
    fun `interrupts a fiber blocked in Deferred await`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val deferred = runtime.runValue(Deferred.make<Int, Nothing>())
        assertTrue(interruptWhenBlocked(runtime, inside, inside.reach().andThen(deferred.await())).isInterruption())
    }

    @Test
    fun `interrupts a fiber blocked in Thread sleep inside sync`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val subject = inside.reach().andThen(Effect.sync { Thread.sleep(30_000) })
        assertTrue(interruptWhenBlocked(runtime, inside, subject).isInterruption())
    }

    @Test
    fun `interrupts a fiber looping over CPU work without blocking`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val looping = inside.reach().andThen(Effect.iterate(0L, { true }) { n -> Effect.sync { spin(10); n + 1 } })
        val program = effect<Exit<Long, Nothing>, Nothing> {
            val fiber = looping.fork().bind()
            inside.awaitReached().bind()
            fiber.interrupt().bind()
        }
        assertTrue(runtime.runValue(program).isInterruption())
    }

    @Test
    fun `interruption of a busy step takes effect at the next step`() = withRuntime { runtime ->
        val spinning = CountDownLatch(1)
        val release = AtomicBoolean(false)
        val log = CopyOnWriteArrayList<String>()
        val busy = Effect.sync { spinning.countDown(); while (!release.get()) Thread.onSpinWait(); log.add("busy step finished") }
            .andThen(Effect.sync { log.add("next step ran") })
        val program = effect<Exit<Boolean, Nothing>, Nothing> {
            val fiber = busy.fork().bind()
            Effect.sync { spinning.await() }.bind()
            fiber.interruptFork().bind()
            Effect.sync { release.set(true) }.bind()
            fiber.await().bind()
        }
        assertTrue(runtime.runValue(program).isInterruption())
        assertEquals(listOf("busy step finished"), log.toList())
    }

    @Test
    fun `an uninterruptible region defers the interruption until it ends`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val log = CopyOnWriteArrayList<String>()
        val subject = inside.reach().andThen(release.pass()).andThen(Effect.sync { log.add("region finished") })
            .uninterruptible()
            .andThen(Effect.sync { log.add("after region") })
        val program = effect<Pair<FiberStatus<Boolean, Nothing>, Exit<Boolean, Nothing>>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interruptFork().bind()
            val status = fiber.status().bind()
            release.open().bind()
            status to fiber.await().bind()
        }
        val (statusAfterInterrupt, exit) = runtime.runValue(program)
        assertEquals(FiberStatus.Running, statusAfterInterrupt)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("region finished"), log.toList())
    }

    @Test
    fun `an interruption deferred by an uninterruptible region that ends the fiber is not dropped`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val subject = inside.reach().andThen(release.pass()).map { "completed" }.uninterruptible()
        val program = effect<Exit<String, Nothing>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interruptFork().bind()
            release.open().bind()
            fiber.await().bind()
        }
        val exit = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "a deferred interruption was dropped, exit was $exit")
    }

    @Test
    fun `a deferred interruption takes effect before the continuation of the region runs`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val log = CopyOnWriteArrayList<String>()
        val subject = inside.reach().andThen(release.pass()).uninterruptible().map { log.add("continuation ran") }
        val program = effect<Exit<Boolean, Nothing>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interruptFork().bind()
            release.open().bind()
            fiber.await().bind()
        }
        val exit = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `restore makes the masked part interruptible while the rest of the mask still runs`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val subject = Effect.uninterruptibleMask { restore ->
            restore(inside.reach().andThen(Effect.never)).exit().flatMap { exit ->
                Effect.sync { log.add("masked tail saw interruption ${exit.isInterruption()}") }
            }
        }.andThen(Effect.sync { log.add("after mask") })
        val exit = interruptWhenBlocked(runtime, inside, subject)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("masked tail saw interruption true"), log.toList())
    }

    @Test
    fun `restore inside an outer uninterruptible region keeps it uninterruptible`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val log = CopyOnWriteArrayList<String>()
        val subject = Effect.uninterruptibleMask { restore ->
            restore(inside.reach().andThen(release.pass()).andThen(Effect.sync { log.add("restored part finished") }))
        }.uninterruptible().andThen(Effect.sync { log.add("after region") })
        val program = effect<Exit<Boolean, Nothing>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interruptFork().bind()
            release.open().bind()
            fiber.await().bind()
        }
        val exit = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("restored part finished"), log.toList())
    }

    @Test
    fun `interruptible opens a hole in an uninterruptible region`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val subject = inside.reach().andThen(Effect.never).interruptible().uninterruptible()
        assertTrue(interruptWhenBlocked(runtime, inside, subject).isInterruption())
    }

    @Test
    fun `recovery handlers in an interruptible region neither run nor stop an external interruption`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val handlers: List<Pair<String, (Effect<Unit, String>) -> Effect<Any?, Any?>>> = listOf(
            "catch" to { blocked -> blocked.catch { log.add("catch"); Effect.unit } },
            "catchCause" to { blocked -> blocked.catchCause { log.add("catchCause"); Effect.unit } },
            "result" to { blocked -> blocked.result().map { log.add("result") } },
            "exit" to { blocked -> blocked.exit().map { log.add("exit") } },
            "matchCause" to { blocked -> blocked.matchCause({ log.add("matchCause failure") }, { log.add("matchCause success") }) },
            "retry" to { blocked -> blocked.retry(Schedule.recurs(3)).catchCause { log.add("retry"); Effect.unit } },
            "effect block" to { blocked ->
                effect<String, Nothing> {
                    try {
                        blocked.result().bind()
                        "bound"
                    } catch (thrown: Exception) {
                        log.add("effect block caught $thrown")
                        "caught"
                    }
                }.map { log.add("effect block returned $it") }
            },
        )
        handlers.forEach { (name, wrap) ->
            val inside = Checkpoint()
            val blocked: Effect<Unit, String> = inside.reach().andThen(Effect.never)
            val exit = interruptWhenBlocked(runtime, inside, wrap(blocked))
            assertTrue(exit.isInterruption(), "$name let the fiber end with $exit")
        }
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `self interruption is an ordinary failure that catchCause recovers`() = withRuntime { runtime ->
        val program = Effect.interrupt
            .catchCause { cause -> Effect.success(cause.hasInterruptsOnly()) }
            .flatMap { recovered -> Effect.sleep(1.milliseconds).map { recovered } }
        assertEquals(true, runtime.runValue(program))
        assertEquals(true, runtime.runValue(program.fork().flatMap { it.join() }))
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test
    fun `an unrecovered self interruption ends the fiber as interrupted`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val exit = runtime.runExit(Effect.interrupt.andThen(Effect.sync { log.add("after") }))
        assertTrue(exit.isInterruption())
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `onInterrupt runs only when the effect is interrupted`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        runtime.runExit(Effect.success(1).onInterrupt(Effect.sync { log.add("success") }))
        runtime.runExit(Effect.fail("e").onInterrupt(Effect.sync { log.add("failure") }))
        runtime.runExit(Effect.die(IllegalStateException()).onInterrupt(Effect.sync { log.add("defect") }))
        val inside = Checkpoint()
        interruptWhenBlocked(runtime, inside, inside.reach().andThen(Effect.never).onInterrupt(Effect.sync { log.add("interruption") }))
        assertEquals(listOf("interruption"), log.toList())
    }

    @Test
    fun `a finalizer can block after the fiber was interrupted out of a blocking call`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val finalizer = Effect.sync {
            log.add("flag ${Thread.currentThread().isInterrupted}")
            Thread.sleep(5)
            log.add("slept")
        }
        val subject = inside.reach().andThen(Effect.sync { Thread.sleep(30_000) }).ensuring(finalizer)
        val exit = interruptWhenBlocked(runtime, inside, subject)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("flag false", "slept"), log.toList())
    }

    @Test
    fun `a finalizer can block after the fiber was interrupted while parked`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val finalizer = Effect.sync {
            log.add("flag ${Thread.currentThread().isInterrupted}")
            Thread.sleep(5)
            log.add("slept")
        }
        val subject = inside.reach().andThen(Effect.never).ensuring(finalizer)
        val exit = interruptWhenBlocked(runtime, inside, subject)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("flag false", "slept"), log.toList())
    }

    @Test
    fun `a finalizer can block after the fiber was interrupted during CPU work`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = AtomicBoolean(false)
        val log = CopyOnWriteArrayList<String>()
        val finalizer = Effect.sync {
            log.add("flag ${Thread.currentThread().isInterrupted}")
            Thread.sleep(5)
            log.add("slept")
        }
        val subject = inside.reach()
            .andThen(Effect.sync { while (!release.get()) Thread.onSpinWait() })
            .andThen(Effect.never)
            .ensuring(finalizer)
        val program = effect<Exit<Nothing, Nothing>, Nothing> {
            val fiber = subject.fork().bind()
            inside.awaitReached().bind()
            fiber.interruptFork().bind()
            Effect.sync { release.set(true) }.bind()
            fiber.await().bind()
        }
        val exit = runtime.runValue(program)
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("flag false", "slept"), log.toList())
    }

    private fun interruptCallerThread(runtime: EffectRuntime, inside: Checkpoint, subject: Effect<Any?, Any?>): Pair<Exit<Any?, Any?>, Boolean>? {
        val outcome = CompletableFuture<Pair<Exit<Any?, Any?>, Boolean>>()
        val caller = Thread.ofPlatform().daemon(true).start {
            val exit = runtime.runExit(subject)
            outcome.complete(exit to Thread.currentThread().isInterrupted)
        }
        inside.awaitBlockedNow()
        caller.interrupt()
        caller.join(java.time.Duration.ofSeconds(5))
        return outcome.getNow(null)
    }

    @Test
    fun `interrupting the thread of runExit interrupts a root fiber blocked in Thread sleep`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val outcome = interruptCallerThread(runtime, inside, inside.reach().andThen(Effect.sync { Thread.sleep(30_000) }))
        assertTrue(outcome != null, "runExit did not return after its thread was interrupted")
        assertTrue(outcome.first.isInterruption(), "exit was ${outcome.first}")
        assertTrue(outcome.second, "the interrupt flag of the caller was not restored")
    }

    @Test
    fun `interrupting the thread of runExit interrupts a root fiber parked in Effect never`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val outcome = interruptCallerThread(runtime, inside, inside.reach().andThen(Effect.never))
        assertTrue(outcome != null, "runExit did not return after its thread was interrupted")
        assertTrue(outcome.first.isInterruption(), "exit was ${outcome.first}")
        assertTrue(outcome.second, "the interrupt flag of the caller was not restored")
    }

    @Test
    fun `random interruptions of masked regions never lose a release or leave the interrupt flag set`() = withRuntime { runtime ->
        val random = Random.seeded(424242L)
        repeat(1_000) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val flagged = AtomicInteger()
            val work = random.nextBetween(0, 2_000)
            val delay = random.nextBetween(0, 4_000)
            val blocking = random.nextBoolean()
            val subject = Effect.uninterruptibleMask { restore ->
                Effect.sync { acquired.incrementAndGet() }.andThen(
                    restore(Effect.sync { spin(work) }.andThen(if (blocking) Effect.sync { Thread.sleep(30_000) } else Effect.never))
                        .exit()
                        .flatMap {
                            Effect.sync {
                                if (Thread.currentThread().isInterrupted) flagged.incrementAndGet()
                                Thread.sleep(0, 1)
                                released.incrementAndGet()
                            }
                        },
                )
            }.andThen(Effect.never)
            val program = subject.fork().flatMap { fiber -> Effect.sync { spin(delay) }.andThen(fiber.interrupt()) }
            val exit = runtime.runValue(program)
            assertTrue(exit.isInterruption(), "iteration $iteration ended with $exit")
            assertEquals(acquired.get(), released.get(), "iteration $iteration lost a release")
            assertEquals(0, flagged.get(), "iteration $iteration ran a finalizer with the interrupt flag set")
        }
    }

    @Test
    fun `random interruptions during uninterruptible regions are deferred and never dropped`() = withRuntime { runtime ->
        val random = Random.seeded(99L)
        repeat(500) { iteration ->
            val inside = Checkpoint()
            val release = Gate()
            val after = AtomicInteger()
            val work = random.nextBetween(0, 3_000)
            val subject = inside.reach().andThen(Effect.sync { spin(work) }).andThen(release.pass())
                .uninterruptible()
                .andThen(Effect.sync { after.incrementAndGet() })
            val program = subject.fork().flatMap { fiber ->
                inside.awaitReached()
                    .andThen(Effect.sync { spin(random.nextBetween(0, 3_000)) })
                    .andThen(fiber.interruptFork())
                    .andThen(release.open())
                    .andThen(fiber.await())
            }
            val exit = runtime.runValue(program)
            assertTrue(exit.isInterruption(), "iteration $iteration ended with $exit")
            assertEquals(0, after.get(), "iteration $iteration ran the step after the region")
        }
    }
}
