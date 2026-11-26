package io.effectivelabs.effect

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class RaceStartupTest {
    @Test
    fun `a contender that wins before the others are forked still interrupts them`() {
        val started = AtomicInteger()
        val executor = FiberExecutor { fiber ->
            val thread = Thread.ofVirtual().start(fiber)
            if (started.getAndIncrement() == 0) thread.join()
        }
        EffectRuntime.create(executor = executor).use { runtime ->
            val outcome = CompletableFuture<Exit<String, Nothing>>()
            Thread.ofVirtual().start { outcome.complete(runtime.runExit(Effect.success("first").race(Effect.never))) }
            assertEquals(Exit.Success("first"), outcome.get(5, TimeUnit.SECONDS))
        }
    }
}
