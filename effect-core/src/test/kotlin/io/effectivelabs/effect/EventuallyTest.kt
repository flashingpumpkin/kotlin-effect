package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class EventuallyTest {
    @Test
    fun `succeeds after any number of typed failures`() {
        val attempts = AtomicInteger()
        val flaky: Effect<String, String> = Effect.defer {
            if (attempts.incrementAndGet() <= 1_000) Effect.fail("not yet") else Effect.success("done")
        }
        assertEquals(Success("done"), runWith(FakeClock(), flaky.eventually()))
        assertEquals(1_001, attempts.get())
    }

    @Test
    fun `returns at once when the effect succeeds the first time`() {
        val attempts = AtomicInteger()
        val ok: Effect<Int, String> = Effect.sync { attempts.incrementAndGet() }
        assertEquals(Success(1), runWith(FakeClock(), ok.eventually()))
        assertEquals(1, attempts.get())
    }

    @Test
    fun `does not retry a defect`() {
        val attempts = AtomicInteger()
        val dying: Effect<Int, String> = Effect.defer { attempts.incrementAndGet(); Effect.die(IllegalStateException("bug")) }
        val exit = exitWith(FakeClock(), dying.eventually())
        assertEquals("bug", assertIs<Exit.Failure<Nothing>>(exit).cause.defects.single().message)
        assertEquals(1, attempts.get())
    }
}
