package io.effectivelabs.effect

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ConcurrentCollectingTest {
    private val concurrencies = listOf(Concurrency.Unbounded, Concurrency.bounded(1), Concurrency.bounded(3), Concurrency.bounded(64))

    @Test
    fun `forEach keeps input order when later items finish first`() = withRuntime { runtime ->
        val finished = List(9) { CountDownLatch(1) }
        val program = Effect.forEach(0..8, Concurrency.Unbounded) { n ->
            Effect.sync {
                if (n < 8) check(finished[n + 1].await(10, TimeUnit.SECONDS))
                finished[n].countDown()
                n * 10
            }
        }
        assertEquals((0..8).map { it * 10 }, runtime.runValue(program))
    }

    @Test
    fun `forEach keeps input order for every concurrency`() = withRuntime { runtime ->
        concurrencies.forEach { concurrency ->
            val program = Effect.forEach(1..30, concurrency) { n -> Effect.sleep((n % 4).milliseconds).map { n * 2 } }
            assertEquals((1..30).map { it * 2 }, runtime.runValue(program), "$concurrency")
        }
    }

    @Test
    fun `unbounded forEach runs every item at the same time`() = withRuntime { runtime ->
        val allRunning = CountDownLatch(50)
        val program = Effect.forEach(1..50, Concurrency.Unbounded) { n ->
            Effect.sync {
                allRunning.countDown()
                check(allRunning.await(10, TimeUnit.SECONDS))
                n
            }
        }
        assertEquals((1..50).toList(), runtime.runValue(program))
    }

    @Test
    fun `bounded forEach reaches its limit and never exceeds it`() = withRuntime { runtime ->
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val barrier = CyclicBarrier(4)
        val program = Effect.forEach(1..40, Concurrency.bounded(4)) { n ->
            Effect.sync {
                peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                barrier.await(10, TimeUnit.SECONDS)
                running.decrementAndGet()
                n
            }
        }
        assertEquals((1..40).toList(), runtime.runValue(program))
        assertEquals(4, peak.get())
    }

    @Test
    fun `bounded forEach with a limit of one runs the items one after another in order`() = withRuntime { runtime ->
        val order = CopyOnWriteArrayList<Int>()
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val program = Effect.forEach(1..20, Concurrency.bounded(1)) { n ->
            Effect.sync { peak.accumulateAndGet(running.incrementAndGet(), ::maxOf); order.add(n) }
                .andThen(Effect.sleep(1.milliseconds))
                .andThen(Effect.sync { running.decrementAndGet() })
        }
        runtime.runValue(program)
        assertEquals((1..20).toList(), order.toList())
        assertEquals(1, peak.get())
    }

    @Test
    fun `the first failure interrupts the siblings and waits for their finalizers`() = withRuntime { runtime ->
        concurrencies.filter { it != Concurrency.bounded(1) }.forEach { concurrency ->
            val siblingsInside = CountDownLatch(2)
            val acquired = AtomicInteger()
            val finalized = AtomicInteger()
            val started = ConcurrentHashMap.newKeySet<Int>()
            val sibling = { n: Int ->
                Effect.acquireUseRelease(
                    Effect.sync { started.add(n); acquired.incrementAndGet() },
                    { Effect.sync { if (n <= 2) siblingsInside.countDown() }.andThen(Effect.never) },
                    { _ -> Effect.sleep(10.milliseconds).andThen(Effect.sync { finalized.incrementAndGet() }) },
                )
            }
            val program = Effect.forEach(1..10, concurrency) { n ->
                if (n == 3) {
                    Effect.sync { started.add(n); check(siblingsInside.await(10, TimeUnit.SECONDS)) }.andThen(Effect.fail("item 3 failed"))
                } else {
                    sibling(n)
                }
            }
            val exit = runtime.runExit(program)
            assertEquals(Cause.fail("item 3 failed"), exit.cause(), "$concurrency")
            assertEquals(acquired.get(), finalized.get(), "$concurrency")
            assertTrue(acquired.get() >= 2, "$concurrency")
            if (concurrency == Concurrency.bounded(3)) assertEquals(setOf(1, 2, 3), started.toSet())
        }
    }

    @Test
    fun `a defect in one branch surfaces as that defect without sibling interruptions`() = withRuntime { runtime ->
        val boom = IllegalStateException("boom")
        concurrencies.forEach { concurrency ->
            val program = Effect.forEach(1..6, concurrency) { n ->
                if (n == 4) Effect.sleep(2.milliseconds).andThen(Effect.sync { throw boom }) else Effect.sleep((n % 3).milliseconds)
            }
            assertEquals(Cause.die(boom), runtime.runExit(program).cause(), "$concurrency")
            val withBlockedSiblings = Effect.forEach(1..6, Concurrency.Unbounded) { n ->
                if (n == 4) Effect.sleep(2.milliseconds).andThen(Effect.sync { throw boom }) else Effect.never
            }
            assertEquals(Cause.die(boom), runtime.runExit(withBlockedSiblings).cause())
        }
    }

    @Test
    fun `interrupting the parent interrupts and awaits every branch`() = withRuntime { runtime ->
        listOf(Concurrency.Unbounded, Concurrency.bounded(5)).forEach { concurrency ->
            val allInside = CountDownLatch(5)
            val finalized = AtomicInteger()
            val parent = Effect.forEach(1..5, concurrency) {
                Effect.sync { allInside.countDown() }.andThen(Effect.never)
                    .ensuring(Effect.sleep(10.milliseconds).andThen(Effect.sync { finalized.incrementAndGet() }))
            }
            val program = effect<Pair<Exit<List<Nothing>, Nothing>, Int>, Nothing> {
                val fiber = parent.fork().bind()
                Effect.sync { check(allInside.await(10, TimeUnit.SECONDS)) }.bind()
                val exit = fiber.interrupt().bind()
                exit to Effect.sync { finalized.get() }.bind()
            }
            val (exit, finalizedWhenInterruptReturned) = runtime.runValue(program)
            assertTrue(exit.isInterruption(), "$concurrency ended with $exit")
            assertEquals(5, finalizedWhenInterruptReturned, "$concurrency")
        }
    }

    @Test
    fun `an empty collection and a single item`() = withRuntime { runtime ->
        concurrencies.forEach { concurrency ->
            assertEquals(emptyList(), runtime.runValue(Effect.forEach(emptyList<Int>(), concurrency) { Effect.success(it) }))
            assertEquals(listOf(2), runtime.runValue(Effect.forEach(listOf(1), concurrency) { Effect.success(it * 2) }))
            assertEquals(Cause.fail("only"), runtime.runExit(Effect.forEach(listOf(1), concurrency) { Effect.fail("only") }).cause())
        }
    }

    @Test
    fun `ten thousand items run unbounded`() = withRuntime { runtime ->
        val program = Effect.forEach(1..10_000, Concurrency.Unbounded) { n -> Effect.sleep(1.milliseconds).map { n.toLong() } }
        assertEquals((1..10_000).map { it.toLong() }, runtime.runValue(program))
    }

    @Test
    fun `all keeps input order and fails with the typed failure`() = withRuntime { runtime ->
        concurrencies.forEach { concurrency ->
            val effects = (1..10).map { n -> Effect.sleep((10 - n).milliseconds).map { n } }
            assertEquals((1..10).toList(), runtime.runValue(Effect.all(effects, concurrency)), "$concurrency")
            val failing = effects.take(3) + Effect.fail("failed") + Effect.never
            assertEquals(Cause.fail("failed"), runtime.runExit(Effect.all(failing, concurrency)).cause(), "$concurrency")
        }
        assertEquals(Pair(1, "two"), runtime.runValue(Effect.all(Effect.success(1), Effect.success("two"), Concurrency.Unbounded)))
    }

    @Test
    fun `partition runs every item and keeps input order on both sides`() = withRuntime { runtime ->
        concurrencies.forEach { concurrency ->
            val ran = AtomicInteger()
            val program = Effect.partition(1..12, concurrency) { n ->
                Effect.sleep((n % 3).milliseconds).andThen(Effect.sync { ran.incrementAndGet() })
                    .flatMap { if (n % 3 == 0) Effect.fail("bad $n") else Effect.success(n) }
            }
            assertEquals(
                Partitioned(listOf(1, 2, 4, 5, 7, 8, 10, 11), listOf("bad 3", "bad 6", "bad 9", "bad 12")),
                runtime.runValue(program),
                "$concurrency",
            )
            assertEquals(12, ran.get(), "$concurrency")
        }
    }

    @Test
    fun `validate collects every failure in input order or returns every success`() = withRuntime { runtime ->
        concurrencies.forEach { concurrency ->
            val check = { n: Int -> Effect.sleep((n % 3).milliseconds).andThen(if (n % 4 == 0) Effect.fail("bad $n") else Effect.success(n)) }
            assertEquals(
                Cause.fail(NonEmptyList.of("bad 4", "bad 8", "bad 12")),
                runtime.runExit(Effect.validate(1..12, concurrency, check)).cause(),
                "$concurrency",
            )
            assertEquals(Exit.Success(listOf(1, 2, 3, 5)), runtime.runExit(Effect.validate(listOf(1, 2, 3, 5), concurrency, check)), "$concurrency")
        }
    }

    @Test
    fun `filter keeps the matching items in input order and stops at a failure`() = withRuntime { runtime ->
        concurrencies.forEach { concurrency ->
            val evens = Effect.filter(1..20, concurrency) { n -> Effect.sleep((n % 3).milliseconds).map { n % 2 == 0 } }
            assertEquals((2..20 step 2).toList(), runtime.runValue(evens), "$concurrency")
            val failing = Effect.filter(1..20, concurrency) { n -> if (n == 7) Effect.fail("seven") else Effect.success(true) }
            assertEquals(Cause.fail("seven"), runtime.runExit(failing).cause(), "$concurrency")
        }
    }

    @Test
    fun `random failures in concurrent forEach never lose a release and always return the real failure`() = withRuntime { runtime ->
        val random = Random.seeded(2718L)
        repeat(500) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val failing = random.nextBetween(1, 9)
            val concurrency = if (random.nextBoolean()) Concurrency.Unbounded else Concurrency.bounded(random.nextBetween(1, 5))
            val works = List(8) { random.nextBetween(0, 3_000) }
            val program = Effect.forEach(1..8, concurrency) { n ->
                Effect.acquireUseRelease(
                    Effect.sync { acquired.incrementAndGet() },
                    { Effect.sync { spin(works[n - 1]) }.andThen(if (n == failing) Effect.fail("item $n failed") else Effect.success(n)) },
                    { _ -> Effect.sync { released.incrementAndGet() } },
                )
            }
            val exit = runtime.runExit(program)
            assertEquals(Cause.fail("item $failing failed"), exit.cause(), "iteration $iteration with $concurrency")
            assertEquals(acquired.get(), released.get(), "iteration $iteration with $concurrency")
            assertFalse(Thread.currentThread().isInterrupted)
        }
    }
}
