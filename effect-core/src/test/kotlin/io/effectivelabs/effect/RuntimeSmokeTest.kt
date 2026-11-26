package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RuntimeSmokeTest {
    private val runtime = EffectRuntime.create()

    @Test
    fun `maps and chains a success`() {
        assertEquals(Success(5), runtime.runSync(Effect.success(2).map { it * 2 }.flatMap { Effect.success(it + 1) }))
    }

    @Test
    fun `returns a typed failure as a result`() {
        assertEquals(Failure("boom"), runtime.runSync(Effect.fail("boom").map { 1 }))
    }

    @Test
    fun `throws a defect out of runSync`() {
        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(Effect.sync { error("bug") }) }
        assertEquals("bug", thrown.failure.defects.single().message)
    }

    @Test
    fun `binds in direct style and stops at the first failure`() {
        val reached = AtomicInteger()
        val program: Effect<Int, String> = effect {
            val one = Effect.success(1).bind()
            reached.incrementAndGet()
            val two: Int = Effect.fail("stop").bind()
            reached.incrementAndGet()
            one + two
        }
        assertEquals(Failure("stop"), runtime.runSync(program))
        assertEquals(1, reached.get())
    }

    @Test
    fun `runs the root fiber on the calling thread`() {
        val caller = Thread.currentThread()
        val seen = runtime.runSync(effect<Thread, Nothing> { Effect.sleep(1.milliseconds).bind(); Thread.currentThread() })
        assertEquals(Success(caller), seen)
    }

    @Test
    fun `is stack safe across a long chain and a large collection`() {
        val chained = (1..200_000).fold<Int, Effect<Int, Nothing>>(Effect.success(0)) { acc, _ -> acc.map { it + 1 } }
        assertEquals(Success(200_000), runtime.runSync(chained))
        assertEquals(Success(100_000), runtime.runSync(Effect.forEach(1..100_000) { Effect.success(it) }.map { it.size }))
    }

    @Test
    fun `runs a finalizer on success, failure and interruption`() {
        val log = CopyOnWriteArrayList<String>()
        runtime.runSync(Effect.success(1).ensuring(Effect.sync { log.add("success") }))
        runtime.runSync(Effect.fail("e").ensuring(Effect.sync { log.add("failure") }))
        val started = CountDownLatch(1)
        val exit = runtime.runExit(
            effect<Exit<Nothing, Nothing>, Nothing> {
                val fiber = Effect.sync { started.countDown() }.andThen(Effect.never).ensuring(Effect.sync { log.add("interrupt") }).fork().bind()
                Effect.sync { started.await() }.bind()
                fiber.interrupt().bind()
            },
        )
        assertEquals(listOf("success", "failure", "interrupt"), log.toList())
        val inner = assertIs<Exit.Success<Exit<Nothing, Nothing>>>(exit).value
        assertTrue(assertIs<Exit.Failure<Nothing>>(inner).cause.hasInterruptsOnly())
    }

    @Test
    fun `interrupts a blocking sleep and defers interruption inside an uninterruptible region`() {
        val log = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val exit = runtime.runExit(
            effect<Exit<Unit, Nothing>, Nothing> {
                val fiber = Effect.sync { entered.countDown(); Thread.sleep(200); log.add("finished critical section") }
                    .uninterruptible()
                    .andThen(Effect.sleep(30.seconds))
                    .andThen(Effect.sync { log.add("must not happen") }.asUnit())
                    .fork()
                    .bind()
                Effect.sync { entered.await() }.bind()
                fiber.interrupt().bind()
            },
        )
        assertEquals(listOf("finished critical section"), log.toList())
        assertIs<Exit.Failure<Nothing>>(assertIs<Exit.Success<Exit<Unit, Nothing>>>(exit).value)
    }

    @Test
    fun `runs unbounded work concurrently and bounded work within its limit`() {
        val allStarted = CountDownLatch(8)
        val unbounded = Effect.forEach(1..8, Concurrency.Unbounded) { n -> Effect.sync { allStarted.countDown(); allStarted.await(); n * 2 } }
        assertEquals(Success((1..8).map { it * 2 }), runtime.runSync(unbounded))

        val running = AtomicInteger()
        val peak = AtomicInteger()
        val bounded = Effect.forEach(1..20, Concurrency.bounded(3)) { n ->
            Effect.sync { peak.accumulateAndGet(running.incrementAndGet(), ::maxOf) }
                .andThen(Effect.sleep(5.milliseconds))
                .andThen(Effect.sync { running.decrementAndGet(); n })
        }
        assertEquals(Success((1..20).toList()), runtime.runSync(bounded))
        assertTrue(peak.get() in 2..3, "peak was ${peak.get()}")
    }

    @Test
    fun `fails fast, interrupts siblings and keeps the typed failure`() {
        val interrupted = AtomicInteger()
        val program = Effect.forEach(1..4, Concurrency.Unbounded) { n ->
            if (n == 3) Effect.sleep(20.milliseconds).andThen(Effect.fail("three failed"))
            else Effect.never.onInterrupt(Effect.sync { interrupted.incrementAndGet() })
        }
        assertEquals(Failure("three failed"), runtime.runSync(program))
        assertEquals(3, interrupted.get())
    }

    @Test
    fun `race returns the first success and interrupts the loser`() {
        val loserInterrupted = AtomicInteger()
        val slow = Effect.never.onInterrupt(Effect.sync { loserInterrupted.incrementAndGet() })
        val fast = Effect.sleep(10.milliseconds).andThen(Effect.success("fast"))
        val failing: Effect<String, String> = Effect.fail("lost")
        assertEquals(Success("fast"), runtime.runSync(slow.race(fast)))
        assertEquals(1, loserInterrupted.get())
        assertEquals(Success("fast"), runtime.runSync(failing.race(fast)))
        assertEquals(Failure("lost"), runtime.runSync(failing.race(failing)))
    }

    @Test
    fun `timeout fails a hanging effect on the calling thread and runs its finalizer`() {
        val caller = Thread.currentThread()
        val log = CopyOnWriteArrayList<Any>()
        val hanging = Effect.sync { log.add(Thread.currentThread()) }
            .andThen(Effect.never)
            .ensuring(Effect.sync { log.add("released") })
        assertEquals(Failure("timed out"), runtime.runSync(hanging.timeout(50.milliseconds) { "timed out" }))
        assertEquals(listOf(caller, "released"), log.toList())
        assertEquals(Success(1), runtime.runSync(Effect.success(1).timeout(1.seconds) { "timed out" }))
        assertEquals(Success("after"), runtime.runSync(Effect.sleep(5.milliseconds).map { "after" }))
    }

    @Test
    fun `a timeout cannot be swallowed by a handler inside it`() {
        val swallowing = Effect.never.catchCause { Effect.success("swallowed") }.result().map { "swallowed" }
        assertEquals(Failure("timed out"), runtime.runSync(swallowing.timeout(30.milliseconds) { "timed out" }))
    }

    @Test
    fun `retries a failure the scheduled number of times`() {
        val attempts = AtomicInteger()
        val flaky = Effect.sync { attempts.incrementAndGet() }.flatMap { n -> if (n < 3) Effect.fail("attempt $n") else Effect.success(n) }
        assertEquals(Success(3), runtime.runSync(flaky.retry(Schedule.spaced(1.milliseconds) and Schedule.recurs(3))))
        attempts.set(0)
        val alwaysFailing = Effect.sync { attempts.incrementAndGet() }.flatMap { Effect.fail("attempt $it") }
        assertEquals(Failure("attempt 4"), runtime.runSync(alwaysFailing.retry(Schedule.recurs(3))))
    }

    @Test
    fun `repeats and returns the schedule output or the last value`() {
        val runs = AtomicInteger()
        assertEquals(Success(2), runtime.runSync(Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurs(2))))
        assertEquals(3, runs.get())
        runs.set(0)
        assertEquals(Success(5), runtime.runSync(Effect.sync { runs.incrementAndGet() }.repeatUntil { it == 5 }))
    }

    @Test
    fun `a scope releases in reverse order and passes the exit to the finalizer`() {
        val log = CopyOnWriteArrayList<String>()
        fun resource(name: String): context(ResourceScope) () -> Effect<String, Nothing> = {
            Effect.acquireRelease(Effect.sync { log.add("open $name"); name }) { opened, exit ->
                Effect.sync { log.add("close $opened ${exit::class.simpleName}") }
            }
        }
        val program: Effect<String, String> = Effect.scoped {
            val a = resource("a")(contextOf<ResourceScope>()).bind()
            val b = resource("b")(contextOf<ResourceScope>()).bind()
            Effect.fail("failed with $a and $b").bind()
        }
        assertEquals(Failure("failed with a and b"), runtime.runSync(program))
        assertEquals(listOf("open a", "open b", "close b Failure", "close a Failure"), log.toList())
    }

    @Test
    fun `partitions and validates`() {
        val check = { n: Int -> if (n % 2 == 0) Effect.success(n) else Effect.fail("odd $n") }
        assertEquals(Success(Partitioned(listOf(2, 4), listOf("odd 1", "odd 3"))), runtime.runSync(Effect.partition(1..4, Concurrency.Unbounded, check)))
        assertEquals(Failure(NonEmptyList.of("odd 1", "odd 3")), runtime.runSync(Effect.validate(1..4, f = check)))
        assertEquals(Success(listOf(2, 4)), runtime.runSync(Effect.validate(listOf(2, 4), f = check)))
    }

    @Test
    fun `a deferred hands a value between fibers and a future completes`() {
        val program: Effect<Int, Nothing> = effect {
            val deferred = Deferred.make<Int, Nothing>().bind()
            val waiter = deferred.await().map { it + 1 }.fork().bind()
            deferred.succeed(41).bind()
            waiter.join().bind()
        }
        assertEquals(Success(42), runtime.runSync(program))
        assertEquals(Success(42), runtime.runFuture(program).get())
    }

    @Test
    fun `forked fibers are virtual threads by default`() {
        val forkedOnVirtualThread = Effect.sync { Thread.currentThread().isVirtual }.fork().flatMap { it.join() }
        assertEquals(Success(true), runtime.runSync(forkedOnVirtualThread))
    }

    @Test
    fun `a platform thread backend runs forked fibers on platform threads`() {
        val platform = EffectRuntime.create(executor = FiberExecutor.platformThreads())
        val forkedOnVirtualThread = Effect.sync { Thread.currentThread().isVirtual }.fork().flatMap { it.join() }
        assertEquals(Success(false), platform.runSync(forkedOnVirtualThread))
        assertEquals(Success((1..50).toList()), platform.runSync(Effect.forEach(1..50, Concurrency.Unbounded) { Effect.success(it) }))
    }

    @Test
    fun `a pooled executor backend hands back threads with a clean interrupt flag`() {
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        val pooled = EffectRuntime.create(executor = FiberExecutor.of(pool))
        val interruptedWhileBlocked = effect<Unit, Nothing> {
            val entered = CountDownLatch(1)
            val fiber = Effect.sync { entered.countDown() }.andThen(Effect.never).fork().bind()
            Effect.sync { entered.await() }.bind()
            fiber.interrupt().bind()
        }
        repeat(200) { pooled.runSync(interruptedWhileBlocked) }
        val flagsSeenByNewWork = (1..20).map { pool.submit<Boolean> { Thread.currentThread().isInterrupted }.get() }
        pool.shutdown()
        assertEquals(List(20) { false }, flagsSeenByNewWork)
    }

    @Test
    fun `a parent interrupts its children when it ends`() {
        val childStarted = CountDownLatch(1)
        val childStopped = CountDownLatch(1)
        val child = Effect.sync { childStarted.countDown() }.andThen(Effect.never).onInterrupt(Effect.sync { childStopped.countDown() })
        runtime.runSync(child.fork().andThen(Effect.sync { childStarted.await() }))
        assertEquals(0L, childStopped.count)
    }
}
