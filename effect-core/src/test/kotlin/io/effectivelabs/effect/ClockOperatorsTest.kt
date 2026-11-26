package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.time.Instant
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ClockOperatorsTest {
    @Test
    fun `delay sleeps on the runtime clock before the effect runs`() {
        val clock = FakeClock(Instant.parse("2026-01-01T00:00:00Z"))
        val result = runWith(clock, Effect.now().delay(250.milliseconds))
        assertEquals(Success(Instant.parse("2026-01-01T00:00:00.250Z")), result)
        assertEquals(listOf(250.milliseconds), clock.delays)
    }

    @Test
    fun `timed pairs the value with the time the effect took on the runtime clock`() {
        val clock = FakeClock()
        val result = runWith(clock, Effect.sleep(40.milliseconds).andThen(Effect.success("done")).timed())
        assertEquals(Success(40.milliseconds to "done"), result)
    }

    @Test
    fun `interrupting a fiber that waits on a future cancels the future`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val future = CompletableFuture<String>()
        val exit = runtime.runValue(
            effect {
                val fiber = inside.reach().andThen(Effect.future { future }).fork().bind()
                inside.awaitBlocked().bind()
                fiber.interrupt().bind()
            },
        )
        assertTrue(exit.isInterruption(), "expected interruption, got $exit")
        assertTrue(future.isCancelled)
    }
}
