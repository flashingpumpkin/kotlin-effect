package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class TimeoutStartupTest {
    @Test
    fun `a deadline that passes before the timed effect starts still times it out`() {
        val started = AtomicInteger()
        val executor = FiberExecutor { fiber ->
            val thread = Thread.ofVirtual().start(fiber)
            if (started.getAndIncrement() == 0) thread.join()
        }
        EffectRuntime.create(clock = FakeClock(), executor = executor).use { runtime ->
            val ran = AtomicBoolean(false)
            val result = runtime.runSync(Effect.sync { ran.set(true); "late" }.timeout(1.seconds) { "timed out" })
            assertEquals(Failure("timed out"), result)
            assertFalse(ran.get())
        }
    }
}
