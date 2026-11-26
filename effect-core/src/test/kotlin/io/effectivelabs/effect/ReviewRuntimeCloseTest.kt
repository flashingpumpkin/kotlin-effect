package io.effectivelabs.effect

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class ReviewRuntimeCloseTest {
    @Test
    fun `a daemon forked by a finalizer while the runtime closes does not outlive close`() {
        val runtime = EffectRuntime.create()
        val inside = Checkpoint()
        val escaped = CompletableFuture<Fiber<Nothing, Nothing>>()
        runtime.runFork(inside.reach().andThen(Effect.never).ensuring(Effect.never.forkDaemon().map { escaped.complete(it) }))
        inside.awaitBlockedNow()
        runtime.close()
        val daemon = escaped.get(10, TimeUnit.SECONDS)
        val status = runtime.runValue(daemon.status())
        runtime.runValue(daemon.interruptFork())
        assertIs<FiberStatus.Done<*, *>>(status, "a daemon was still running after close returned")
    }

    @Test
    fun `close called from an uninterruptible fiber of the same runtime returns`() {
        val runtime = EffectRuntime.create()
        val closer = runtime.runFork(Effect.sync { runtime.close() }.uninterruptible())
        assertNotNull(runtime.exitWithin(closer), "close never returned inside the fiber")
    }
}
