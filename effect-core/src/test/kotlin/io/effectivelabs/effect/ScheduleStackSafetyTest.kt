package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class ScheduleStackSafetyTest {
    @Test
    fun `repeat through 200_000 recurrences does not overflow the stack`() {
        val runs = AtomicInteger()
        val result = runWith(FakeClock(), Effect.sync { runs.incrementAndGet() }.repeat(Schedule.recurs(200_000)))
        assertEquals(Success(200_000), result)
        assertEquals(200_001, runs.get())
    }

    @Test
    fun `retry through 200_000 failures does not overflow the stack`() {
        val attempts = AtomicInteger()
        val flaky: Effect<Int, String> = Effect.defer {
            val attempt = attempts.incrementAndGet()
            if (attempt <= 200_000) Effect.fail("failure $attempt") else Effect.success(attempt)
        }
        assertEquals(Success(200_001), runWith(FakeClock(), flaky.retry(Schedule.forever)))
    }

    @Test
    fun `retry that exhausts a schedule of 200_000 recurrences does not overflow the stack`() {
        val attempts = AtomicInteger()
        val failing: Effect<Int, Int> = Effect.defer { Effect.fail(attempts.incrementAndGet()) }
        assertEquals(dev.forkhandles.result4k.Failure(200_001), runWith(FakeClock(), failing.retry(Schedule.recurs(200_000))))
    }

    @Test
    fun `eventually through 200_000 failures does not overflow the stack`() {
        val attempts = AtomicInteger()
        val flaky: Effect<Int, String> = Effect.defer {
            val attempt = attempts.incrementAndGet()
            if (attempt <= 200_000) Effect.fail("failure $attempt") else Effect.success(attempt)
        }
        assertEquals(Success(200_001), runWith(FakeClock(), flaky.eventually()))
    }
}
