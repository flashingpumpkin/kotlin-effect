@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

class ReviewTimeoutTest {
    private class ForkEnds : FiberObserver {
        val ended = CountDownLatch(1)

        override fun onStart(fiber: FiberId, origin: FiberOrigin) {}

        override fun onSuspend(fiber: FiberId) {}

        override fun onResume(fiber: FiberId) {}

        override fun onEnd(fiber: FiberId, origin: FiberOrigin) {
            if (origin == FiberOrigin.Fork) ended.countDown()
        }
    }

    @Test
    fun `a timeout that fires inside an uninterruptible step of an effect block is raised when the step ends`() {
        val watchdog = ForkEnds()
        EffectRuntime.create(Clock.system(), Random.system(), FiberExecutor.virtualThreads(), watchdog).use { runtime ->
            val log = CopyOnWriteArrayList<String>()
            val exit = runtime.runExit(
                effect<String, String> {
                    Effect.sync { check(watchdog.ended.await(10, TimeUnit.SECONDS)) }.uninterruptible().bind()
                    log.add("ran after the deadline")
                    "completed"
                }.timeout(1.milliseconds) { "timed out" },
            )
            assertEquals(Exit.fail("timed out"), exit)
            assertEquals(emptyList(), log.toList())
        }
    }

    @Test
    fun `a fiber forked inside a timed out effect does not outlive the timeout`() {
        val clock = ManualClock()
        EffectRuntime.create(clock = clock).use { runtime ->
            val child = AtomicReference<Fiber<Nothing, Nothing>>()
            val timed = Effect.never.fork()
                .flatMap { fiber -> Effect.sync { child.set(fiber); clock.fire() } }
                .andThen(Effect.never)
                .timeout(1.milliseconds) { "timed out" }
            val status = runtime.runValue(timed.exit().flatMap { child.get().status() })
            assertIs<FiberStatus.Done<*, *>>(status, "the child forked by the timed out effect is still running")
        }
    }

    @Test
    fun `a timeout that fires inside an uninterruptible step does not run the continuation of the step`() {
        val watchdog = ForkEnds()
        EffectRuntime.create(Clock.system(), Random.system(), FiberExecutor.virtualThreads(), watchdog).use { runtime ->
            val log = CopyOnWriteArrayList<String>()
            val exit = runtime.runExit(
                Effect.sync { check(watchdog.ended.await(10, TimeUnit.SECONDS)) }
                    .uninterruptible()
                    .map { log.add("ran after the deadline") }
                    .timeout(1.milliseconds) { "timed out" },
            )
            assertEquals(Exit.fail("timed out"), exit)
            assertEquals(emptyList(), log.toList())
        }
    }
}
