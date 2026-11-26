package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ScopeTest {
    @Test
    fun `acquireRelease releases in reverse order with the exit of the scope`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        fun program(last: Effect<String, String>): Effect<String, String> = Effect.scoped {
            Effect.acquireRelease(Effect.sync { log.add("open a"); "a" }) { resource, exit ->
                Effect.sync { log.add("close $resource ${exit::class.simpleName}") }
            }.bind()
            Effect.acquireRelease(Effect.sync { log.add("open b"); "b" }) { resource: String -> Effect.sync { log.add("close $resource") } }.bind()
            last.bind()
        }
        assertEquals(Exit.Success("done"), runtime.runExit(program(Effect.success("done"))))
        assertEquals(Cause.fail("failed"), runtime.runExit(program(Effect.fail("failed"))).cause())
        assertEquals(
            List(2) { listOf("open a", "open b", "close b") }.let { (success, failure) -> success + "close a Success" + failure + "close a Failure" },
            log.toList(),
        )
    }

    @Test
    fun `every finalizer runs even when one dies and the result is that defect`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val boom = IllegalStateException("release died")
        val program: Effect<String, String> = Effect.scoped {
            Effect.acquireRelease(Effect.success("a")) { resource: String -> Effect.sync { log.add("close $resource") } }.bind()
            Effect.acquireRelease(Effect.success("b")) { _: String -> Effect.die(boom) }.bind()
            Effect.acquireRelease(Effect.success("c")) { resource: String -> Effect.sync { log.add("close $resource") } }.bind()
            "done"
        }
        assertEquals(Cause.die(boom), runtime.runExit(program).cause())
        assertEquals(listOf("close c", "close a"), log.toList())
    }

    @Test
    fun `a dying finalizer after a failure keeps the failure and adds the defect`() = withRuntime { runtime ->
        val boom = IllegalStateException("release died")
        val program: Effect<String, String> = Effect.scoped {
            Effect.acquireRelease(Effect.success("a")) { _: String -> Effect.die(boom) }.bind()
            Effect.fail("failed").bind()
        }
        val cause = runtime.runExit(program).cause()
        assertEquals(listOf("failed"), cause.failures)
        assertEquals(listOf<Throwable>(boom), cause.defects)
    }

    @Test
    fun `resources are released when the scoped fiber is interrupted`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val program: Effect<Unit, Nothing> = Effect.scoped {
            Effect.acquireRelease(Effect.success("a")) { resource, exit ->
                Effect.sleep(10.milliseconds).andThen(Effect.sync { log.add("close $resource interrupted=${exit.isInterruption()}") })
            }.bind()
            inside.reach().andThen(Effect.never).bind()
        }
        val exit = runtime.runValue(
            effect {
                val fiber = program.fork().bind()
                inside.awaitBlocked().bind()
                fiber.interrupt().bind()
            },
        )
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("close a interrupted=true"), log.toList())
    }

    @Test
    fun `acquire in acquireRelease is uninterruptible and its resource is still released`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val release = Gate()
        val log = CopyOnWriteArrayList<String>()
        val program: Effect<Unit, Nothing> = Effect.scoped {
            Effect.acquireRelease(inside.reach().andThen(release.pass()).andThen(Effect.sync { log.add("acquired"); "a" })) { resource: String ->
                Effect.sync { log.add("close $resource") }
            }.bind()
            Effect.sync { log.add("used") }.asUnit().bind()
        }
        val exit = runtime.runValue(
            effect {
                val fiber = program.fork().bind()
                inside.awaitBlocked().bind()
                fiber.interruptFork().bind()
                release.open().bind()
                fiber.await().bind()
            },
        )
        assertTrue(exit.isInterruption(), "exit was $exit")
        assertEquals(listOf("acquired", "close a"), log.toList())
    }

    @Test
    fun `addFinalizer registers a finalizer that sees the exit of the scope`() = withRuntime { runtime ->
        val seen = CopyOnWriteArrayList<Exit<Any?, Any?>>()
        val program: Effect<Int, String> = Effect.scoped {
            Effect.addFinalizer { exit -> Effect.sync { seen.add(exit) } }.bind()
            Effect.fail("failed").bind()
        }
        assertEquals(Cause.fail("failed"), runtime.runExit(program).cause())
        assertEquals(listOf<Exit<Any?, Any?>>(Exit.Failure(Cause.fail("failed"))), seen.toList())
    }

    @Test
    fun `a manually made scope runs nothing until it is closed and then releases in reverse order`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val program = effect<List<String>, Nothing> {
            val scope = ResourceScope.make().bind()
            scope.addFinalizer { exit -> Effect.sync { log.add("first $exit") } }.bind()
            scope.addFinalizer { exit -> Effect.sync { log.add("second $exit") } }.bind()
            val beforeClose = Effect.sync { log.toList() }.bind()
            scope.close(Exit.success("closed")).bind()
            beforeClose
        }
        assertEquals(emptyList(), runtime.runValue(program))
        assertEquals(listOf("second ${Exit.success("closed")}", "first ${Exit.success("closed")}"), log.toList())
    }

    @Test
    fun `a finalizer added after the scope closed runs at once with the exit of the close`() = withRuntime { runtime ->
        val seen = CopyOnWriteArrayList<Exit<Any?, Any?>>()
        val program = effect<List<Exit<Any?, Any?>>, Nothing> {
            val scope = ResourceScope.make().bind()
            scope.close(Exit.fail("closed")).bind()
            scope.addFinalizer { exit -> Effect.sync { seen.add(exit) } }.bind()
            Effect.sync { seen.toList() }.bind()
        }
        assertEquals(listOf<Exit<Any?, Any?>>(Exit.fail("closed")), runtime.runValue(program))
    }

    @Test
    fun `forkScoped interrupts the fiber when the scope closes and waits for it`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val background = inside.reach().andThen(Effect.never)
            .onInterrupt(Effect.sleep(10.milliseconds).andThen(Effect.sync { log.add("background interrupted") }))
        val program: Effect<String, Nothing> = Effect.scoped {
            background.forkScoped().bind()
            inside.awaitBlocked().bind()
            Effect.sync { log.add("block finished") }.bind()
            "done"
        }
        assertEquals("done", runtime.runValue(program))
        assertEquals(listOf("block finished", "background interrupted"), log.toList())
    }

    @Test
    fun `forkIn ties the fiber to the scope instead of the fiber that forked it`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val background = inside.reach().andThen(Effect.never).onInterrupt(Effect.sync { log.add("background interrupted") })
        val program = effect<Triple<FiberStatus<Nothing, Nothing>, FiberStatus<Nothing, Nothing>, List<String>>, Nothing> {
            val scope = ResourceScope.make().bind()
            val fiber = background.forkIn(scope).fork().flatMap { it.join() }.bind()
            inside.awaitBlocked().bind()
            val afterForkerEnded = fiber.status().bind()
            scope.close(Exit.success(Unit)).bind()
            Triple(afterForkerEnded, fiber.status().bind(), Effect.sync { log.toList() }.bind())
        }
        val (afterForkerEnded, afterClose, logAfterClose) = runtime.runValue(program)
        assertEquals(FiberStatus.Running, afterForkerEnded)
        assertTrue(assertIs<FiberStatus.Done<Nothing, Nothing>>(afterClose).exit.isInterruption())
        assertEquals(listOf("background interrupted"), logAfterClose)
    }

    @Test
    fun `resources acquired concurrently in a scope are all released when a later step fails`() = withRuntime { runtime ->
        val acquired = AtomicInteger()
        val released = CopyOnWriteArrayList<Exit<Any?, Any?>>()
        val program: Effect<Unit, String> = Effect.scoped {
            Effect.forEach(1..40, Concurrency.bounded(4)) { n ->
                Effect.acquireRelease(Effect.sleep((n % 3).milliseconds).andThen(Effect.sync { acquired.incrementAndGet(); n })) { _, exit ->
                    Effect.sync { released.add(exit) }
                }
            }.bind()
            Effect.fail("later step failed").bind()
        }
        assertEquals(Cause.fail("later step failed"), runtime.runExit(program).cause())
        assertEquals(40, acquired.get())
        assertEquals(List(40) { Exit.fail("later step failed") }, released.toList())
    }

    @Test
    fun `resources acquired by siblings are released when one concurrent acquisition fails`() = withRuntime { runtime ->
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        val program: Effect<Unit, String> = Effect.scoped {
            Effect.forEach(1..20, Concurrency.Unbounded) { n ->
                if (n == 10) {
                    Effect.sleep(5.milliseconds).andThen(Effect.fail("acquisition $n failed"))
                } else {
                    Effect.acquireRelease(Effect.sync { acquired.incrementAndGet(); n }) { _: Int -> Effect.sync { released.incrementAndGet() } }
                }
            }.asUnit().bind()
        }
        assertEquals(Cause.fail("acquisition 10 failed"), runtime.runExit(program).cause())
        assertEquals(acquired.get(), released.get())
    }

    @Test
    fun `scopes interrupted or failed at random points release every concurrently acquired resource`() = withRuntime { runtime ->
        val random = Random.seeded(1618L)
        repeat(300) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val failAt = random.nextBetween(1, 13)
            val interruptAfter = random.nextBetween(0, 20_000)
            val interrupting = random.nextBoolean()
            val concurrency = if (random.nextBoolean()) Concurrency.Unbounded else Concurrency.bounded(random.nextBetween(1, 5))
            val works = List(12) { random.nextBetween(0, 2_000) }
            val scoped: Effect<Unit, String> = Effect.scoped {
                Effect.forEach(1..12, concurrency) { n ->
                    Effect.acquireRelease(Effect.sync { spin(works[n - 1]); acquired.incrementAndGet(); n }) { _: Int ->
                        Effect.sync { released.incrementAndGet() }
                    }.flatMap { if (it == failAt && !interrupting) Effect.fail("failed at $it") else Effect.unit }
                }.bind()
                if (interrupting) Effect.never.bind() else Unit
            }
            val program = scoped.fork().flatMap { fiber ->
                if (interrupting) Effect.sync { spin(interruptAfter) }.andThen(fiber.interrupt()) else fiber.await()
            }
            val exit = runtime.runValue(program)
            if (interrupting) {
                assertTrue(exit.isInterruption(), "iteration $iteration ended with $exit")
            } else {
                assertEquals(Cause.fail("failed at $failAt"), exit.cause(), "iteration $iteration")
            }
            assertEquals(acquired.get(), released.get(), "iteration $iteration")
        }
    }
}
