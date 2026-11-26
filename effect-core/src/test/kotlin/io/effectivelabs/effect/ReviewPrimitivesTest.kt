package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration

class ReviewPrimitivesTest {
    @Test
    fun `a cached source that ran to completion is not run again when its caller is interrupted at the end of its uninterruptible part`() =
        withRuntime { runtime ->
            val inside = Checkpoint()
            val gate = Gate()
            val completed = AtomicInteger()
            val source = inside.reach().andThen(gate.pass()).andThen(Effect.sync { completed.incrementAndGet() }).uninterruptible()
            val get = runtime.runValue(source.cached())
            val leader = runtime.runFork(get)
            inside.awaitBlockedNow()
            runtime.runValue(leader.interruptFork())
            gate.openNow()
            assertNotNull(runtime.exitWithin(leader))
            runtime.runValue(get)
            assertEquals(1, completed.get())
        }

    @Test
    fun `Deferred complete runs its effect once and every waiter sees the same outcome`() = withRuntime { runtime ->
        val runs = AtomicInteger()
        val deferred = runtime.runValue(Deferred.make<Int, Nothing>())
        runtime.runValue(deferred.complete(Effect.sync { runs.incrementAndGet() }))
        val first = runtime.runValue(deferred.await())
        val second = runtime.runValue(deferred.await())
        assertEquals(listOf(1, 1), listOf(first, second))
        assertEquals(1, runs.get())
    }

    @Test
    fun `an exponential schedule from a zero base keeps retrying past a thousand attempts`() = withRuntime { runtime ->
        val result = runtime.runSync(Effect.fail("still failing").retry(Schedule.exponential(Duration.ZERO) and Schedule.recurs(1_100)))
        assertEquals(Failure("still failing"), result)
    }

    @Test
    fun `a fork that the executor rejects fails the parent without hanging it`() {
        val pool = Executors.newSingleThreadExecutor()
        pool.shutdown()
        val runtime = EffectRuntime.create(executor = FiberExecutor.of(pool))
        val outcome = CompletableFuture<Exit<Fiber<Unit, Nothing>, Nothing>>()
        Thread.ofVirtual().start { outcome.complete(runtime.runExit(Effect.unit.fork())) }
        val exit = try {
            outcome.get(10, TimeUnit.SECONDS)
        } catch (timedOut: TimeoutException) {
            null
        }
        assertNotNull(exit, "the parent never ended after its fork was rejected")
        assertDefect(exit, RejectedExecutionException::class.java)
    }
}
