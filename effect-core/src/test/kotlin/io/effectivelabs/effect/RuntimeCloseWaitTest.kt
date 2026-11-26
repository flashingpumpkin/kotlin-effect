package io.effectivelabs.effect

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertTrue

class RuntimeCloseWaitTest {
    @Test
    fun `close waits for the finalizer of a daemon that was forked while it was closing`() {
        val runtime = EffectRuntime.create()
        val firstRunning = CountDownLatch(1)
        val lateRunning = CountDownLatch(1)
        val lateFinalized = AtomicBoolean(false)
        val late = Effect.sync { lateRunning.countDown() }
            .andThen(Effect.never)
            .ensuring(Effect.sync { Thread.sleep(50); lateFinalized.set(true) })
        val first = Effect.sync { firstRunning.countDown() }
            .andThen(Effect.never)
            .ensuring(late.forkDaemon().andThen(Effect.sync { lateRunning.await() }))
        runtime.runFork(first)
        firstRunning.await()

        runtime.close()

        assertTrue(lateFinalized.get(), "close returned before the late daemon's finalizer had finished")
    }
}
