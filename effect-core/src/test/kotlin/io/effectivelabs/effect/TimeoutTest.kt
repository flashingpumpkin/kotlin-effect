package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TimeoutTest {
    @Test
    fun `an effect that completes in time keeps its success or failure`() = withRuntime { runtime ->
        assertEquals(Exit.Success(1), runtime.runExit(Effect.success(1).timeout(1.seconds) { "timed out" }))
        assertEquals(Cause.fail("own failure"), runtime.runExit(Effect.fail("own failure").timeout(1.seconds) { "timed out" }).cause())
        assertEquals(Exit.Success(2), runtime.runExit(Effect.success(2).timeoutOrElse(1.seconds) { Effect.success(-1) }))
    }

    @Test
    fun `a late effect fails with the timeout error or continues with the fallback`() = withRuntime { runtime ->
        assertEquals(Cause.fail("timed out"), runtime.runExit(Effect.never.timeout(10.milliseconds) { "timed out" }).cause())
        assertEquals(Exit.Success("fallback"), runtime.runExit(Effect.never.timeoutOrElse(10.milliseconds) { Effect.success("fallback") }))
    }

    @Test
    fun `a late effect times out when the watchdog fires`() {
        val clock = ManualClock()
        EffectRuntime.create(clock = clock).use { runtime ->
            val inside = Checkpoint()
            val fiber = runtime.runFork(inside.reach().andThen(Effect.never).timeout(1.seconds) { "timed out" })
            inside.awaitBlockedNow()
            clock.fire()
            assertEquals(Cause.fail("timed out"), runtime.runValue(fiber.await()).cause())
        }
    }

    @Test
    fun `the timed effect runs on the calling thread`() = withRuntime { runtime ->
        val caller = Thread.currentThread()
        val seen = runtime.runValue(Effect.sync { Thread.currentThread() }.andThen(Effect.never).timeoutOrElse(5.milliseconds) { Effect.sync { Thread.currentThread() } })
        assertSame(caller, seen)
        val onForkedFiber = Effect.sync { Thread.currentThread() }.flatMap { outer ->
            Effect.sync { Thread.currentThread() }.timeout(1.seconds) { "timed out" }.map { inner -> outer === inner }
        }
        assertEquals(Exit.Success(true), runtime.runExit(onForkedFiber.fork().flatMap { it.join() }))
    }

    @Test
    fun `finalizers of the timed out effect run before the timeout error is returned`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val inside = Checkpoint()
        val timed = inside.reach().andThen(Effect.never)
            .ensuring(Effect.sleep(20.milliseconds).andThen(Effect.sync { log.add("inner finalized") }))
            .ensuring(Effect.sync { log.add("outer finalized") })
            .timeout(10.milliseconds) { "timed out" }
            .catch { error -> Effect.sync { log.add("handled $error") } }
        runtime.runValue(timed)
        assertTrue(inside.isReached())
        assertEquals(listOf("inner finalized", "outer finalized", "handled timed out"), log.toList())
    }

    @Test
    fun `a handler inside the timed effect cannot swallow the timeout`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val blocked: Effect<String, String> = Effect.never
        val swallowing: List<Effect<String, String>> = listOf(
            blocked.catch { Effect.sync { log.add("catch"); "swallowed" } },
            blocked.catchCause { Effect.sync { log.add("catchCause"); "swallowed" } },
            blocked.result().map { log.add("result"); "swallowed" },
            blocked.exit().map { log.add("exit"); "swallowed" },
            blocked.retry(Schedule.recurs(5)).catchCause { Effect.sync { log.add("retry"); "swallowed" } },
            effect {
                try {
                    blocked.bind()
                } catch (thrown: Exception) {
                    log.add("effect block caught $thrown")
                    "swallowed"
                }
            },
        )
        swallowing.forEach { effect ->
            assertEquals(Cause.fail("timed out"), runtime.runExit(effect.timeout(5.milliseconds) { "timed out" }).cause())
        }
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `when the inner timeout fires first the outer effect continues`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val nested = Effect.never
            .timeout(5.milliseconds) { "inner" }
            .catch { error -> Effect.sync { log.add("caught $error") }.map { "recovered from $error" } }
            .flatMap { value -> Effect.sleep(1.milliseconds).map { "$value then continued" } }
            .timeout(30.seconds) { "outer" }
        assertEquals(Exit.Success("recovered from inner then continued"), runtime.runExit(nested))
        assertEquals(listOf("caught inner"), log.toList())
    }

    @Test
    fun `when the outer timeout fires first the inner fallback does not run and the inner watchdog stops`() {
        val threads = TrackingThreads()
        EffectRuntime.create(executor = FiberExecutor.of(threads)).use { runtime ->
            val log = CopyOnWriteArrayList<String>()
            val nested = Effect.never
                .timeoutOrElse(30.seconds) { Effect.sync { log.add("inner fallback") }.map { "inner" } }
                .timeout(5.milliseconds) { "outer" }
            val program = nested.exit().flatMap { exit -> Effect.sync { exit to threads.stillAliveAfterJoining() } }
            val (exit, alive) = runtime.runValue(program)
            assertEquals(Cause.fail("outer"), exit.cause())
            assertEquals(emptyList(), log.toList())
            assertEquals(emptyList(), alive.map { it.name })
        }
    }

    @Test
    fun `a timeout around concurrent forEach interrupts every branch and waits for its finalizer`() = withRuntime { runtime ->
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        val program = Effect.forEach(1..8, Concurrency.Unbounded) {
            Effect.acquireUseRelease(
                Effect.sync { acquired.incrementAndGet() },
                { Effect.never },
                { _ -> Effect.sleep(5.milliseconds).andThen(Effect.sync { released.incrementAndGet() }) },
            )
        }.timeout(20.milliseconds) { "timed out" }
        val exit = runtime.runExit(program.exit().flatMap { exit -> Effect.sync { exit to released.get() } })
        val (inner, releasedWhenReturned) = (exit as Exit.Success).value
        assertEquals(Cause.fail("timed out"), inner.cause())
        assertEquals(acquired.get(), releasedWhenReturned)
    }

    @Test
    fun `a late success from an uninterruptible region is kept`() {
        val clock = ManualClock()
        val threads = TrackingThreads()
        EffectRuntime.create(clock = clock, executor = FiberExecutor.of(threads)).use { runtime ->
            val inside = Checkpoint()
            val release = Gate()
            val timed = inside.reach().andThen(release.pass()).map { "late" }.uninterruptible().timeout(1.seconds) { "timed out" }
            val fiber = runtime.runFork(timed)
            inside.awaitBlockedNow()
            clock.fire()
            assertEquals(emptyList(), threads.stillAliveAfterJoining(except = inside.thread()).map { it.name })
            release.openNow()
            assertEquals(Exit.Success("late"), runtime.runValue(fiber.await()))
        }
    }

    @Test
    fun `a timeout inside an uninterruptible region waits for the effect and keeps its result`() {
        val clock = ManualClock()
        val threads = TrackingThreads()
        EffectRuntime.create(clock = clock, executor = FiberExecutor.of(threads)).use { runtime ->
            val inside = Checkpoint()
            val release = Gate()
            val log = CopyOnWriteArrayList<String>()
            val timed = inside.reach().andThen(release.pass()).map { "finished" }
                .timeout(1.seconds) { "timed out" }
                .flatMap { value -> Effect.sync { log.add("after timeout") }.map { value } }
                .uninterruptible()
            val fiber = runtime.runFork(timed)
            inside.awaitBlockedNow()
            clock.fire()
            assertEquals(emptyList(), threads.stillAliveAfterJoining(except = inside.thread()).map { it.name })
            release.openNow()
            assertEquals(Exit.Success("finished"), runtime.runValue(fiber.await()))
            assertEquals(listOf("after timeout"), log.toList())
        }
    }

    @Test
    fun `an external interruption of a timed fiber wins over its timeout`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val timed = inside.reach().andThen(Effect.never)
            .timeoutOrElse(30.seconds) { Effect.sync { log.add("fallback") } }
        val program = effect<Exit<Boolean, Nothing>, Nothing> {
            val fiber = timed.fork().bind()
            inside.awaitBlocked().bind()
            fiber.interrupt().bind()
        }
        assertTrue(runtime.runValue(program).isInterruption())
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `the caller thread is not left interrupted and can block after a timeout fired`() = withRuntime { runtime ->
        val program = Effect.never.timeout(5.milliseconds) { "timed out" }
            .catch { Effect.sync { Thread.currentThread().isInterrupted } }
            .flatMap { flagged -> Effect.sync { Thread.sleep(2); flagged } }
        assertEquals(Exit.Success(false), runtime.runExit(program))
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test
    fun `a watchdog that fires before the timed effect starts never leaves the fiber interrupted`() {
        val clock = ManualClock().also { it.fire() }
        EffectRuntime.create(clock = clock, executor = FiberExecutor.of(ForkedFiberFinishesBeforeForkReturns())).use { runtime ->
            val log = CopyOnWriteArrayList<String>()
            val program = Effect.success(1).timeout(1.seconds) { "timed out" }
                .result()
                .flatMap { outcome -> Effect.sync { log.add("continued after $outcome") } }
            val exit = runtime.runExit(program)
            assertEquals(Exit.Success(true), exit, "the timeout ended with $exit")
            assertEquals(1, log.size)
        }
    }

    @Test
    fun `watchdog fibers do not outlive timeouts that complete in time`() {
        val threads = TrackingThreads()
        EffectRuntime.create(executor = FiberExecutor.of(threads)).use { runtime ->
            val program = Effect.forEach(1..1_000) { n -> Effect.success(n).timeout(30.seconds) { "timed out" } }
            assertEquals((1..1_000).toList(), runtime.runSync(program).let { (it as dev.forkhandles.result4k.Success).value })
            assertEquals(1_000, threads.created.size)
            assertEquals(emptyList(), threads.stillAliveAfterJoining().map { it.name })
        }
    }

    @Test
    fun `timeouts racing with completion at random points never lose a release or leak an interruption`() = withRuntime { runtime ->
        val random = Random.seeded(1414L)
        repeat(1_000) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val work = random.nextBetween(0, 3)
            val limit = random.nextBetween(0, 3)
            val uninterruptible = random.nextBetween(0, 4) == 0
            val body = Effect.acquireUseRelease(
                Effect.sync { acquired.incrementAndGet() },
                { Effect.sleep(work.milliseconds).map { "done" }.let { if (uninterruptible) it.uninterruptible() else it } },
                { _ -> Effect.sync { released.incrementAndGet() } },
            )
            val program = body.timeout(limit.milliseconds) { "timed out" }
                .flatMap { value -> Effect.sync { Thread.sleep(0, 1) }.map { value } }
            val exit = runtime.runExit(program)
            assertTrue(
                exit == Exit.Success("done") || (exit is Exit.Failure && exit.cause == Cause.fail("timed out")),
                "iteration $iteration ended with $exit",
            )
            assertEquals(acquired.get(), released.get(), "iteration $iteration")
            assertFalse(Thread.currentThread().isInterrupted, "iteration $iteration")
        }
    }
}

private class ForkedFiberFinishesBeforeForkReturns : ThreadFactory {
    private val delegate = Thread.ofVirtual().factory()

    override fun newThread(task: Runnable): Thread {
        val worker = delegate.newThread(task)
        worker.start()
        worker.join()
        return delegate.newThread {}
    }
}
